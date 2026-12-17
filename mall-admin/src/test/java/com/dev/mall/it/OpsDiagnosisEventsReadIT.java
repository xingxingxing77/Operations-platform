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

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * W-P2 运行事件时间线只读接口 {@code GET /ops/diagnoses/{runId}/events} 的集成测试：
 * <ul>
 *   <li>只下发 event_class=1 普通诊断事件，event_class=2 账务事件不混入；</li>
 *   <li>ts 取事件行 create_time 的本地 ISO 字符串，不是读取时刻；payload 原样回读；</li>
 *   <li>按 seq 升序，支持 sinceSeq 游标增量与 limit 截断；</li>
 *   <li>sinceSeq 负数、limit 越界返回 400 固定错码；run 不存在 404；未登录 401。</li>
 * </ul>
 *
 * <p>夹具使用 997_431 保留号段；@BeforeEach 建事件（乱序插入以证明 seq ASC），@AfterEach 删净并回读为零。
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
class OpsDiagnosisEventsReadIT {

    private static final long INCIDENT_ID = 997_431L;
    private static final String INCIDENT_NO = "INC-ITW2-0001";
    private static final ObjectMapper JSON = new ObjectMapper();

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
        runId = seedRun();
        // 故意乱序插入：seq 3 → 1 → 4(账务) → 2，接口必须按 seq ASC 且排除 event_class=2
        seedEvent(runId, 3, "run_completed", null, null,
                "{\"runId\":" + runId + ",\"final_status\":3,\"nested\":{\"k\":1}}",
                "2026-12-16 22:40:25", 1);
        seedEvent(runId, 1, "run_queued", null, null,
                "{\"runId\":" + runId + ",\"note\":\"启动\"}",
                "2026-12-16 22:40:23", 1);
        seedBudgetEvent(runId, 4, "2026-12-16 22:40:26");
        seedEvent(runId, 2, "agent.started", "order", "order-investigation",
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"role\":\"INVESTIGATOR\",\"note\":\"中文\"}",
                "2026-12-16 22:40:24", 1);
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
    @DisplayName("时间线：只回 event_class=1 的三条事件，seq 升序，ts 等于 create_time，payload 原样")
    void timelineReturnsOrdinaryEventsInSeqOrderWithOriginalTs() throws Exception {
        JsonNode data = dataOf(mockMvc.perform(get("/ops/diagnoses/" + runId + "/events"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.run_id").value((int) runId))
                .andExpect(jsonPath("$.data.last_event_seq").value(4))
                .andExpect(jsonPath("$.data.events.length()").value(3))
                .andReturn());

        JsonNode events = data.path("events");
        assertThat(events.get(0).path("seq").asLong()).isEqualTo(1);
        assertThat(events.get(1).path("seq").asLong()).isEqualTo(2);
        assertThat(events.get(2).path("seq").asLong()).isEqualTo(3);
        assertThat(events.get(0).path("event_type").asText()).isEqualTo("run_queued");
        assertThat(events.get(1).path("event_type").asText()).isEqualTo("agent.started");
        assertThat(events.get(2).path("event_type").asText()).isEqualTo("run_completed");
        assertThat(events.get(0).path("agent_id").isNull()).as("agent_id 为库列值，可为 null").isTrue();
        assertThat(events.get(0).path("task_id").isNull()).isTrue();
        assertThat(events.get(1).path("agent_id").asText()).isEqualTo("order");
        assertThat(events.get(1).path("task_id").asText()).isEqualTo("order-investigation");

        // ts 等于各自 create_time（本地时间 ISO），不是读取时刻
        assertThat(events.get(0).path("ts").asText()).isEqualTo("2026-12-16T22:40:23");
        assertThat(events.get(1).path("ts").asText()).isEqualTo("2026-12-16T22:40:24");
        assertThat(events.get(2).path("ts").asText()).isEqualTo("2026-12-16T22:40:25");

        // payload 原样回读（JSON 对象），账务事件没有混入
        assertThat(events.get(0).path("payload").path("note").asText()).isEqualTo("启动");
        assertThat(events.get(1).path("payload").path("role").asText()).isEqualTo("INVESTIGATOR");
        assertThat(events.get(1).path("payload").path("note").asText()).isEqualTo("中文");
        assertThat(events.get(2).path("payload").path("nested").path("k").asInt()).isEqualTo(1);
        List<String> types = new ArrayList<>();
        for (JsonNode event : events) {
            types.add(event.path("event_type").asText());
        }
        assertThat(types).doesNotContain("budget_reserved");
    }

    @Test
    @DisplayName("sinceSeq 增量与 limit 截断；超限/负值返回 400 固定错码")
    void sinceSeqAndLimitWorkAndRejectOutOfRange() throws Exception {
        JsonNode afterOne = dataOf(mockMvc.perform(get("/ops/diagnoses/" + runId + "/events")
                        .param("sinceSeq", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.last_event_seq").value(4))
                .andReturn());
        assertThat(seqs(afterOne)).containsExactly(2L, 3L);

        JsonNode afterThree = dataOf(mockMvc.perform(get("/ops/diagnoses/" + runId + "/events")
                        .param("sinceSeq", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.last_event_seq").value(4))
                .andReturn());
        assertThat(seqs(afterThree)).isEmpty();

        JsonNode limited = dataOf(mockMvc.perform(get("/ops/diagnoses/" + runId + "/events")
                        .param("sinceSeq", "1").param("limit", "2"))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(seqs(limited)).containsExactly(2L, 3L);

        JsonNode truncated = dataOf(mockMvc.perform(get("/ops/diagnoses/" + runId + "/events")
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(seqs(truncated)).containsExactly(1L);

        mockMvc.perform(get("/ops/diagnoses/" + runId + "/events").param("limit", "501"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("OPS_LIMIT_INVALID")));
        mockMvc.perform(get("/ops/diagnoses/" + runId + "/events").param("limit", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("OPS_LIMIT_INVALID")));
        mockMvc.perform(get("/ops/diagnoses/" + runId + "/events").param("sinceSeq", "-1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("OPS_SINCE_SEQ_INVALID")));
    }

    @Test
    @DisplayName("不存在的 run ⇒ 404 OPS_RUN_NOT_FOUND；未登录走后台鉴权 401")
    void unknownRunIs404AndAnonymousIsRejected() throws Exception {
        mockMvc.perform(get("/ops/diagnoses/999999999/events"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value(containsString("OPS_RUN_NOT_FOUND")));

        MvcResult anonymous = mockMvc.perform(get("/ops/diagnoses/" + runId + "/events")
                        .header("Authorization", "Bearer not-a-real-admin-token"))
                .andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
        assertThat(anonymous.getResponse().getContentAsString()).contains("缺少后台登录态");
    }

    // ------------------------------------------------------------------ helpers

    private static JsonNode dataOf(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsString()).get("data");
    }

    private static List<Long> seqs(JsonNode data) {
        List<Long> seqs = new ArrayList<>();
        for (JsonNode event : data.path("events")) {
            seqs.add(event.path("seq").asLong());
        }
        return seqs;
    }

    private static void seedIncident() {
        update("INSERT INTO ops_incident (id, incident_no, fingerprint, type, severity, status, order_id,"
                + " order_sn, title, detected_at, last_seen_at, detect_count) VALUES (" + INCIDENT_ID + ", '"
                + INCIDENT_NO + "', 'A3:997431:oms_order', 'PAY_ORDER_MISMATCH', 2, 1, " + INCIDENT_ID + ","
                + " 'IT-W2-997431', 'IT W-P2 时间线夹具事件', NOW(), NOW(), 1)");
    }

    private static long seedRun() {
        update("INSERT INTO ops_diagnosis_run (incident_id, status, last_event_seq, model_version)"
                + " VALUES (" + INCIDENT_ID + ", 3, 4, 'it-w2-model')");
        return scalar("SELECT MAX(id) FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID);
    }

    private static void seedEvent(long runId, long seq, String type, String agentId, String taskId,
                                  String payload, String createTime, int eventClass) {
        update("INSERT INTO ops_diagnosis_event (run_id, seq, event_type, agent_id, task_id, payload,"
                + " create_time, event_class) VALUES (" + runId + ", " + seq + ", '" + type + "', "
                + (agentId == null ? "NULL" : "'" + agentId + "'") + ", "
                + (taskId == null ? "NULL" : "'" + taskId + "'") + ", '"
                + payload.replace("'", "''") + "', '" + createTime + "', " + eventClass + ")");
    }

    /** 账务事件 event_class=2 必须带齐四个账务字段（表上 CHECK ck_ops_diag_event_budget_full）。 */
    private static void seedBudgetEvent(long runId, long seq, String createTime) {
        update("INSERT INTO ops_diagnosis_event (run_id, seq, event_type, payload, create_time, event_class,"
                + " reservation_id, budget_event_kind, price_table_version, fx_rate_version)"
                + " VALUES (" + runId + ", " + seq + ", 'budget_reserved', '{}', '" + createTime + "', 2,"
                + " 'it-w2-resv-" + runId + "-" + seq + "', 1, 'it-w2-price-v1', 'it-w2-fx-v1')");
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
