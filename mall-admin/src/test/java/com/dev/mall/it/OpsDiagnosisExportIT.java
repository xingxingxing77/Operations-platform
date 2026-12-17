package com.dev.mall.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * W-P5 运行导出接口 {@code GET /ops/diagnoses/{runId}/export} 的集成测试：
 * <ul>
 *   <li>导出包含 schema_version / exported_at / run / hypotheses / missing_evidence / diagnosis /
 *       step_trace / agents / messages / events 十块；</li>
 *   <li>run/hypotheses/diagnosis/step_trace/agents/messages/events 与详情、/agents、/messages、/events 同源一致；</li>
 *   <li>events 只含 event_class=1、按 seq 升序；账务事件不进导出、不计入 step_count；</li>
 *   <li>导出递归剔除凭据类与原始 prompt/response 键，token 计数与 digest 保留；</li>
 *   <li>不存在的 run 回 404 OPS_RUN_NOT_FOUND；未登录走后台鉴权错误。</li>
 * </ul>
 *
 * <p>夹具使用 997_441 保留号段；@AfterEach 删净并回读为零。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-m5e-diagnosis-placeholder-not-a-secret",
        "mall.ops.repair.precheck-secret=it-m7b2b-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class)
class OpsDiagnosisExportIT {

    private static final long INCIDENT_ID = 997_441L;
    private static final String INCIDENT_NO = "INC-ITW5-0001";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> FORBIDDEN_KEYS = Set.of(
            "token", "password", "secret", "apikey", "api_key", "authorization",
            "credential", "prompt", "response", "raw_prompt", "raw_response");

    @Autowired
    private MockMvc mockMvc;

    private long runId;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
        seedIncident();
        seedRun();
        runId = scalar("SELECT MAX(id) FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID);
        seedEvent(runId, 1, "run_queued", null, null,
                "{\"runId\":" + runId + "}", "2026-12-17 10:00:00");
        seedEvent(runId, 2, "agent.started", "order", "order-investigation",
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"role\":\"INVESTIGATOR\","
                        + "\"taskId\":\"order-investigation\"}", "2026-12-17 10:00:01");
        seedEvent(runId, 3, "agent.handoff", null, "order-investigation",
                "{\"runId\":" + runId + ",\"from\":\"coordinator\",\"to\":\"order\","
                        + "\"taskId\":\"order-investigation\",\"objective\":\"核验订单\"}",
                "2026-12-17 10:00:01");
        seedEvent(runId, 4, "tool.completed", "order", null,
                "{\"runId\":" + runId + ",\"agentId\":\"order\","
                        + "\"tool\":\"db_readonly:order_snapshot\",\"digest\":\"ok\",\"ms\":10,"
                        + "\"dependency\":\"db\",\"ok\":true,\"attempts\":1,\"round\":0,"
                        + "\"phase\":\"initial\",\"evidence_id\":91}", "2026-12-17 10:00:02");
        seedEvent(runId, 5, "llm.completed", "order", null,
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"role\":\"INVESTIGATOR\","
                        + "\"stage\":\"investigate\",\"model\":\"it-w5-model\","
                        + "\"promptTokens\":60,\"completionTokens\":40,\"totalTokens\":100,"
                        + "\"latencyMs\":120,\"finishReason\":\"stop\"}", "2026-12-17 10:00:02");
        seedEvent(runId, 6, "evidence.added", "order", null,
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"evidenceId\":91,"
                        + "\"sourceType\":\"DB_SNAPSHOT\",\"summary\":\"订单快照\","
                        + "\"trustLevel\":\"AUTHORITATIVE\"}", "2026-12-17 10:00:02");
        seedEvent(runId, 7, "agent.message", null, "order-investigation",
                "{\"runId\":" + runId + ",\"from\":\"order\",\"to\":\"coordinator\","
                        + "\"taskId\":\"order-investigation\",\"kind\":\"result\","
                        + "\"summary\":\"完成\"}", "2026-12-17 10:00:03");
        seedEvent(runId, 8, "agent.completed", "order", null,
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"status\":\"DONE\","
                        + "\"summary\":\"核验完成\"}", "2026-12-17 10:00:04");
        seedEvent(runId, 9, "run_completed", null, null,
                "{\"runId\":" + runId + ",\"finalStatus\":3}", "2026-12-17 10:00:05");
        seedBudgetEvent(runId, 10, "2026-12-17 10:00:05");
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID))
                .as("ops_diagnosis_run 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_event WHERE run_id IN"
                + " (SELECT id FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID + ")"))
                .as("ops_diagnosis_event 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE id = " + INCIDENT_ID))
                .as("ops_incident 残留").isZero();
    }

    @Test
    @DisplayName("导出：十块齐全，run/假设/诊断/step_trace/agents/messages/events 与现有读口同源一致")
    void exportReusesExistingReadViews() throws Exception {
        JsonNode data = dataOf(mockMvc.perform(get("/ops/diagnoses/" + runId + "/export"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn());
        assertThat(fieldNames(data)).containsExactlyInAnyOrder(
                "schema_version", "exported_at", "run", "hypotheses", "missing_evidence",
                "diagnosis", "step_trace", "agents", "messages", "events");
        assertThat(data.path("schema_version").asText()).isEqualTo("v1");
        assertThat(Instant.parse(data.path("exported_at").asText())).isNotNull();

        JsonNode detail = dataOf(mockMvc.perform(get("/ops/diagnoses/" + runId))
                .andExpect(status().isOk()).andReturn());
        JsonNode agents = dataOf(mockMvc.perform(get("/ops/diagnoses/" + runId + "/agents"))
                .andExpect(status().isOk()).andReturn());
        JsonNode messages = dataOf(mockMvc.perform(get("/ops/diagnoses/" + runId + "/messages")
                        .param("pageSize", "100"))
                .andExpect(status().isOk()).andReturn()).path("list");
        JsonNode timeline = dataOf(mockMvc.perform(get("/ops/diagnoses/" + runId + "/events")
                        .param("limit", "500"))
                .andExpect(status().isOk()).andReturn()).path("events");

        JsonNode run = data.path("run");
        assertThat(run.path("run_id").asLong()).isEqualTo(runId);
        assertThat(run.path("incident_id").asLong()).isEqualTo(INCIDENT_ID);
        assertThat(run.path("status").asText()).isEqualTo("DONE");
        assertThat(run.path("model_version").asText()).isEqualTo("it-w5-model");
        assertThat(run.path("create_time")).isEqualTo(detail.path("create_time"));
        assertThat(run.path("started_at")).isEqualTo(detail.path("started_at"));
        assertThat(run.path("finished_at")).isEqualTo(detail.path("finished_at"));
        assertThat(run.path("terminal_reason")).isEqualTo(detail.path("terminal_reason"));
        assertThat(run.path("step_count").asInt()).as("只数 event_class=1 普通事件").isEqualTo(9);
        assertThat(run.path("duration_ms").asLong()).as("finished_at - create_time").isEqualTo(5000L);

        assertThat(data.path("hypotheses")).isEqualTo(detail.path("hypotheses"));
        assertThat(data.path("missing_evidence")).isEqualTo(detail.path("missing_evidence"));
        assertThat(data.path("diagnosis")).isEqualTo(detail.path("diagnosis"));
        assertThat(data.path("step_trace")).isEqualTo(detail.path("step_trace"));
        assertThat(data.path("agents")).isEqualTo(agents);
        assertThat(data.path("messages")).isEqualTo(messages);
        assertThat(data.path("events")).as("与 W-P2 事件读口同源").isEqualTo(timeline);

        JsonNode events = data.path("events");
        assertThat(events.size()).isEqualTo(9);
        for (int i = 0; i < events.size(); i++) {
            assertThat(events.get(i).path("seq").asInt()).isEqualTo(i + 1);
            assertThat(events.get(i).path("event_type").asText()).isNotEqualTo("budget_reserved");
        }
        assertThat(events.get(0).path("ts").asText()).isEqualTo("2026-12-17T10:00:00");
        assertThat(events.get(4).path("ts").asText()).isEqualTo("2026-12-17T10:00:02");
    }

    @Test
    @DisplayName("导出脱敏：剔除凭据与原始 prompt/response 键，保留 token 计数与 digest")
    void exportStripsSensitiveKeysAndRawContent() throws Exception {
        String sensitiveTrace = "[{\"agent\":\"order\",\"tool\":\"db_readonly:order_snapshot\","
                + "\"params\":{\"order_id\":11,\"token\":\"SENSITIVE-TOKEN-SENTINEL\","
                + "\"password\":\"SENSITIVE-PASSWORD-SENTINEL\",\"secret\":\"SENSITIVE-SECRET-SENTINEL\","
                + "\"apiKey\":\"SENSITIVE-APIKEY-SENTINEL\",\"prompt\":\"RAW-PROMPT-SENTINEL\","
                + "\"response\":\"RAW-RESPONSE-SENTINEL\",\"note\":\"visible\"}}]";
        update("UPDATE ops_diagnosis_run SET step_trace = '" + sensitiveTrace.replace("'", "''")
                + "' WHERE id = " + runId);
        String sensitivePayload = "{\"runId\":" + runId + ",\"agentId\":\"order\","
                + "\"tool\":\"db_readonly:order_snapshot\",\"digest\":\"ok\",\"ms\":10,"
                + "\"dependency\":\"db\",\"ok\":true,\"attempts\":1,\"round\":0,"
                + "\"phase\":\"initial\",\"evidence_id\":91,"
                + "\"token\":\"SENSITIVE-TOKEN-SENTINEL\","
                + "\"password\":\"SENSITIVE-PASSWORD-SENTINEL\","
                + "\"secret\":\"SENSITIVE-SECRET-SENTINEL\","
                + "\"apiKey\":\"SENSITIVE-APIKEY-SENTINEL\","
                + "\"prompt\":\"RAW-PROMPT-SENTINEL\",\"response\":\"RAW-RESPONSE-SENTINEL\"}";
        update("UPDATE ops_diagnosis_event SET payload = '" + sensitivePayload.replace("'", "''")
                + "' WHERE run_id = " + runId + " AND seq = 4");

        MvcResult result = mockMvc.perform(get("/ops/diagnoses/" + runId + "/export"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(body)
                .doesNotContain("SENSITIVE-TOKEN-SENTINEL", "SENSITIVE-PASSWORD-SENTINEL",
                        "SENSITIVE-SECRET-SENTINEL", "SENSITIVE-APIKEY-SENTINEL",
                        "RAW-PROMPT-SENTINEL", "RAW-RESPONSE-SENTINEL");
        JsonNode data = JSON.readTree(body).get("data");
        assertNoForbiddenKeys(data);

        JsonNode params = data.path("step_trace").get(0).path("params");
        assertThat(params.path("note").asText()).isEqualTo("visible");
        assertThat(params.path("order_id").asLong()).isEqualTo(11L);
        assertThat(params.has("token")).isFalse();
        assertThat(params.has("prompt")).isFalse();

        JsonNode toolPayload = data.path("events").get(3).path("payload");
        assertThat(toolPayload.path("tool").asText()).isEqualTo("db_readonly:order_snapshot");
        assertThat(toolPayload.has("token")).isFalse();
        assertThat(toolPayload.has("password")).isFalse();
        JsonNode llmPayload = data.path("events").get(4).path("payload");
        assertThat(llmPayload.path("promptTokens").asInt()).isEqualTo(60);
        assertThat(llmPayload.path("totalTokens").asInt()).isEqualTo(100);
        // 未给 digest 的合法 llm.completed 事件照常导出
        assertThat(data.path("agents").get(0).path("tokens").asInt()).isEqualTo(100);
    }

    @Test
    @DisplayName("不存在的 run ⇒ 404 OPS_RUN_NOT_FOUND；未登录走后台鉴权 401")
    void unknownRunIs404AndAnonymousIsRejected() throws Exception {
        mockMvc.perform(get("/ops/diagnoses/999999999/export"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("OPS_RUN_NOT_FOUND")));

        MvcResult anonymous = mockMvc.perform(get("/ops/diagnoses/" + runId + "/export")
                        .header("Authorization", "Bearer not-a-real-admin-token"))
                .andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
        assertThat(anonymous.getResponse().getContentAsString()).contains("缺少后台登录态");
    }

    // ------------------------------------------------------------------ helpers

    private static JsonNode dataOf(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsString()).get("data");
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new java.util.LinkedHashSet<>();
        Iterator<String> it = node.fieldNames();
        while (it.hasNext()) {
            names.add(it.next());
        }
        return names;
    }

    private static void assertNoForbiddenKeys(JsonNode node) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                assertThat(FORBIDDEN_KEYS)
                        .as("导出含敏感键：" + field.getKey())
                        .doesNotContain(field.getKey().toLowerCase(java.util.Locale.ROOT));
                assertNoForbiddenKeys(field.getValue());
            }
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                assertNoForbiddenKeys(item);
            }
        }
    }

    private static void seedIncident() {
        update("INSERT INTO ops_incident (id, incident_no, fingerprint, type, severity, status, order_id,"
                + " order_sn, title, detected_at, last_seen_at, detect_count) VALUES (" + INCIDENT_ID + ", '"
                + INCIDENT_NO + "', 'A5:997441:oms_order', 'PAY_ORDER_MISMATCH', 2, 1, " + INCIDENT_ID + ","
                + " 'IT-W5-997441', 'IT W-P5 导出夹具事件', NOW(), NOW(), 1)");
    }

    private static void seedRun() {
        update("INSERT INTO ops_diagnosis_run (incident_id, status, hypotheses, missing_evidence,"
                + " diagnosis, step_trace, model_version, create_time, finished_at, last_event_seq)"
                + " VALUES (" + INCIDENT_ID + ", 3, '[{\"id\":\"H1\",\"state\":\"supported\"}]',"
                + " '[\"channel_query\"]', '{\"confidence\":0.8}',"
                + " '[{\"agent\":\"order\",\"tool\":\"db_readonly:order_snapshot\","
                + "\"params\":{\"order_id\":11,\"note\":\"visible\"}}]',"
                + " 'it-w5-model', '2026-12-17 10:00:00', '2026-12-17 10:00:05', 10)");
    }

    private static void seedEvent(long runId, long seq, String type, String agentId, String taskId,
                                  String payload, String createTime) {
        update("INSERT INTO ops_diagnosis_event (run_id, seq, event_type, agent_id, task_id, payload,"
                + " create_time, event_class) VALUES (" + runId + ", " + seq + ", '" + type + "', "
                + (agentId == null ? "NULL" : "'" + agentId + "'") + ", "
                + (taskId == null ? "NULL" : "'" + taskId + "'") + ", '"
                + payload.replace("'", "''") + "', '" + createTime + "', 1)");
    }

    /** 账务事件 event_class=2 必须带齐四个账务字段（表上 CHECK）；导出与 step_count 都不应包含它。 */
    private static void seedBudgetEvent(long runId, long seq, String createTime) {
        update("INSERT INTO ops_diagnosis_event (run_id, seq, event_type, payload, create_time, event_class,"
                + " reservation_id, budget_event_kind, price_table_version, fx_rate_version)"
                + " VALUES (" + runId + ", " + seq + ", 'budget_reserved', '{}', '" + createTime + "', 2,"
                + " 'it-w5-resv-" + runId + "-" + seq + "', 1, 'it-w5-price-v1', 'it-w5-fx-v1')");
    }

    private static void removeFixtures() {
        update("DELETE FROM ops_diagnosis_event WHERE run_id IN"
                        + " (SELECT id FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID + ")",
                "DELETE FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID,
                "DELETE FROM ops_incident WHERE id = " + INCIDENT_ID);
    }

    private static void update(String... sqls) {
        ItSql.update(sqls);
    }

    private static long scalar(String sql) {
        return ItSql.scalarLongOrMinusOne(sql);
    }
}
