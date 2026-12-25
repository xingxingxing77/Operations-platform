package com.dev.mall.it;

import com.dev.mall.admin.ops.repair.OpsRepairGateway;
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
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 阶段 11 X-P1 修复计划中心读口集成测试：列表/详情补齐业务域、事件摘要、订单、最近执行与命令摘要。
 *
 * <p>覆盖：列表行新增字段与每计划最新执行、无执行 null；domain/keyword/riskLevel 服务端筛选；
 * 非法筛选固定 400；详情顶层字段、command_digest/command_summary 与审批挑战同源、
 * dry_run_supported 复用唯一支持集；有效域与事件读口一致；分页与旧筛选不回退。
 *
 * <p>夹具号段 994_2xx（事件）/994_3xx（计划）/994_4xx（执行）/994_5xx（订单），避开已有 990~993/995+ 段。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-x1-read-placeholder-not-a-secret",
        "mall.ops.repair.precheck-secret=it-x1-read-precheck-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(OpsApprovalChallengeIT.OpsApprovalAuthSeam.class)
class OpsRepairCenterReadIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FULL_DIGEST = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static final long INCIDENT_A = 994_201L;
    private static final long INCIDENT_B = 994_202L;
    private static final long PLAN_A = 994_301L;
    private static final long PLAN_B = 994_302L;
    private static final long PLAN_C = 994_303L;
    private static final long RUN_A = 994_601L;
    private static final long EVENT_A = 994_701L;
    private static final long EXEC_A = 994_401L;
    private static final long EXEC_B = 994_402L;
    private static final long ORDER_A = 994_501L;
    private static final long ORDER_B = 994_502L;

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private OpsRepairGateway gateway;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
    }

    @BeforeEach
    void fixtures() throws Exception {
        removeFixtures();
        when(gateway.commandDigest(anyLong(), anyString())).thenReturn(FULL_DIGEST);
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO ops_incident (id, incident_no, fingerprint, type, severity, status, order_id,"
                    + " order_sn, title, detected_at, last_seen_at, detect_count, source) VALUES ("
                    + INCIDENT_A + ", 'INC-ITX1-001', 'A1:" + ORDER_A + ":oms_order', 'PAY_ORDER_MISMATCH', 1, 2, "
                    + ORDER_A + ", 'ITX1-994501', 'ITX1-支付对账异常', NOW(), NOW(), 1, 1)");
            s.execute("INSERT INTO ops_incident (id, incident_no, fingerprint, type, severity, status, order_id,"
                    + " order_sn, title, detected_at, last_seen_at, detect_count, source) VALUES ("
                    + INCIDENT_B + ", 'INC-ITX1-002', 'B2:" + ORDER_B + ":oms_order', 'REFUND_MISMATCH', 3, 2, "
                    + ORDER_B + ", 'ITX1-994502', 'ITX1-退款异常', NOW(), NOW(), 1, 1)");
            insertPlan(PLAN_A, INCIDENT_A, 1, "reconcile_order_payment", 2, 3, "agent",
                    "NULL", "NULL", ORDER_A);
            insertPlan(PLAN_B, INCIDENT_B, 1, "close_paid_order", 1, 7, "admin",
                    "'admin'", "'2026-12-17 10:30:00'", ORDER_B);
            insertPlan(PLAN_C, INCIDENT_A, 2, "replay_es_sync_failure", 0, 11, "agent",
                    "NULL", "NULL", ORDER_A);
            s.execute("INSERT INTO ops_repair_execution (id, plan_id, plan_version, order_id, action, params_digest,"
                    + " params_snapshot, idempotency_key, status, precheck_result, fence) VALUES ("
                    + EXEC_A + ", " + PLAN_A + ", 1, " + ORDER_A + ", 'reconcile_order_payment', '"
                    + "a".repeat(64) + "', JSON_OBJECT('order_id', " + ORDER_A + "), 'it-x1-exec-a', 2,"
                    + " JSON_OBJECT('passed', true), 0)");
            s.execute("INSERT INTO ops_repair_execution (id, plan_id, plan_version, order_id, action, params_digest,"
                    + " params_snapshot, idempotency_key, status, precheck_result, fence, outcome_code, finished_at)"
                    + " VALUES (" + EXEC_B + ", " + PLAN_B + ", 1, " + ORDER_B + ", 'close_paid_order', '"
                    + "b".repeat(64) + "', JSON_OBJECT('order_id', " + ORDER_B + "), 'it-x1-exec-b', 4,"
                    + " JSON_OBJECT('passed', true), 0, 'RECONCILED', '2026-12-17 11:20:00')");
            s.execute("INSERT INTO ops_diagnosis_run (id, incident_id, status) VALUES ("
                    + RUN_A + ", " + INCIDENT_A + ", 3)");
            s.execute("INSERT INTO ops_diagnosis_event (id, run_id, seq, event_type, payload) VALUES ("
                    + EVENT_A + ", " + RUN_A + ", 1, 'repair_plan_created', JSON_OBJECT('runId', " + RUN_A
                    + ", 'planId', " + PLAN_A + ", 'action', 'reconcile_order_payment', 'riskLevel', 2))");
            s.execute("INSERT INTO ops_audit_event (incident_id, actor, action, detail, event_key, create_time)"
                    + " VALUES (" + INCIDENT_A + ", 'agent', 'CREATE', JSON_OBJECT('plan_id', " + PLAN_A
                    + "), 'plan:" + PLAN_A + ":X1_CREATE', '2026-12-17 10:00:00')");
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        removeFixtures();
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement(); ResultSet rs =
                     s.executeQuery("SELECT (SELECT COUNT(*) FROM ops_incident WHERE id IN (" + INCIDENT_A + "," + INCIDENT_B
                             + ")) + (SELECT COUNT(*) FROM ops_repair_plan WHERE id IN (" + PLAN_A + "," + PLAN_B + ","
                             + PLAN_C + ")) + (SELECT COUNT(*) FROM ops_repair_execution WHERE id IN (" + EXEC_A + ","
                             + EXEC_B + "))")) {
            assertThat(rs.next() && rs.getLong(1) == 0L).as("X1 夹具残留必须为 0").isTrue();
        }
    }

    private void insertPlan(long id, long incidentId, int version, String action, int riskLevel, int status,
                            String createdBy, String approvedBySql, String approvedAtSql, long orderId)
            throws Exception {
        String pre = "JSON_ARRAY(JSON_OBJECT('name', '订单存在'))";
        String params = "JSON_OBJECT('order_id', " + orderId + ", 'order_sn', 'ITX1-" + orderId
                + "', 'amount', '199.00', 'currency', 'CNY')";
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            int eligible = status == 3 ? 1 : 0;
            s.execute("INSERT INTO ops_repair_plan (id, incident_id, version, action, preconditions, params,"
                    + " risk_level, status, approval_eligible, approved_by, approved_at, created_by) VALUES ("
                    + id + ", " + incidentId + ", " + version + ", '" + action + "', " + pre + ", " + params + ", "
                    + riskLevel + ", " + status + ", " + eligible + ", " + approvedBySql + ", " + approvedAtSql
                    + ", '" + createdBy + "')");
        }
    }

    private void removeFixtures() throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("DELETE FROM ops_audit_event WHERE incident_id IN (" + INCIDENT_A + "," + INCIDENT_B + ")");
            s.execute("DELETE FROM ops_diagnosis_event WHERE id = " + EVENT_A);
            s.execute("DELETE FROM ops_diagnosis_run WHERE id = " + RUN_A);
            s.execute("DELETE FROM ops_repair_execution WHERE id IN (" + EXEC_A + "," + EXEC_B + ")");
            s.execute("DELETE FROM ops_repair_plan WHERE id IN (" + PLAN_A + "," + PLAN_B + "," + PLAN_C + ")");
            s.execute("DELETE FROM ops_incident WHERE id IN (" + INCIDENT_A + "," + INCIDENT_B + ")");
        }
    }

    private JsonNode listData(String... kv) throws Exception {
        var request = get("/ops/repair-plans");
        for (int i = 0; i < kv.length; i += 2) {
            request = request.param(kv[i], kv[i + 1]);
        }
        MvcResult r = mockMvc.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200)).andReturn();
        return MAPPER.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8)).get("data");
    }

    private JsonNode detailData(long planId) throws Exception {
        MvcResult r = mockMvc.perform(get("/ops/repair-plans/" + planId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200)).andReturn();
        return MAPPER.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8)).get("data");
    }

    private JsonNode summaryData(String... kv) throws Exception {
        var request = get("/ops/repair-plans/summary");
        for (int i = 0; i < kv.length; i += 2) {
            request = request.param(kv[i], kv[i + 1]);
        }
        MvcResult r = mockMvc.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200)).andReturn();
        return MAPPER.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8)).get("data");
    }

    private static JsonNode actionByCode(JsonNode actions, String code) {
        for (JsonNode action : actions) {
            if (code.equals(action.path("code").asText())) {
                return action;
            }
        }
        throw new AssertionError("actions 里找不到 code=" + code + "：" + actions);
    }

    @Test
    @DisplayName("列表：旧字段 + 域/事件摘要/订单/最近执行；无执行计划 latest_execution_* 全 null；按 id 倒序")
    void listShipsCenterFieldsAndNullForNoExecution() throws Exception {
        JsonNode data = listData();
        assertThat(data.get("total").asLong()).isEqualTo(3L);
        JsonNode list = data.get("list");
        assertThat(list.size()).isEqualTo(3);
        assertThat(list.get(0).get("id").asLong()).as("ORDER BY p.id DESC").isEqualTo(PLAN_C);
        assertThat(list.get(1).get("id").asLong()).isEqualTo(PLAN_B);
        assertThat(list.get(2).get("id").asLong()).isEqualTo(PLAN_A);

        JsonNode c = list.get(0);
        assertThat(c.get("domain").asText()).isEqualTo("A");
        assertThat(c.get("incident_title").asText()).isEqualTo("ITX1-支付对账异常");
        assertThat(c.get("incident_severity").asInt()).isEqualTo(1);
        assertThat(c.get("incident_status").asInt()).isEqualTo(2);
        assertThat(c.get("order_id").asLong()).isEqualTo(ORDER_A);
        assertThat(c.get("order_sn").asText()).isEqualTo("ITX1-994501");
        assertThat(c.get("approved_at").isNull()).isTrue();
        for (String k : List.of("latest_execution_id", "latest_execution_status",
                "latest_execution_outcome_code", "latest_execution_finished_at")) {
            assertThat(c.has(k) && c.get(k).isNull()).as("无执行计划的 " + k + " 为 null").isTrue();
        }

        JsonNode b = list.get(1);
        assertThat(b.get("domain").asText()).isEqualTo("B");
        assertThat(b.get("latest_execution_id").asLong()).isEqualTo(EXEC_B);
        assertThat(b.get("latest_execution_status").asInt()).isEqualTo(4);
        assertThat(b.get("latest_execution_outcome_code").asText()).isEqualTo("RECONCILED");
        assertThat(b.get("latest_execution_finished_at").asText()).contains("2026-12-17");
        assertThat(b.get("approved_at").asText()).contains("2026-12-17");

        JsonNode a = list.get(2);
        assertThat(a.get("latest_execution_id").asLong()).isEqualTo(EXEC_A);
        assertThat(a.get("latest_execution_status").asInt()).isEqualTo(2);
        assertThat(a.get("latest_execution_outcome_code").isNull()).isTrue();
        assertThat(a.get("latest_execution_finished_at").isNull()).isTrue();
        assertThat(a.get("created_by").asText()).isEqualTo("agent");
    }

    @Test
    @DisplayName("服务端筛选：domain/keyword/riskLevel 生效，非法筛选 400 固定错码，分页与旧筛选不回退")
    void filtersAndValidation() throws Exception {
        assertThat(listData("domain", "A").get("total").asLong()).isEqualTo(2L);
        JsonNode onlyB = listData("domain", "B");
        assertThat(onlyB.get("total").asLong()).isEqualTo(1L);
        assertThat(onlyB.get("list").get(0).get("id").asLong()).isEqualTo(PLAN_B);

        assertThat(listData("keyword", "ITX1-退款异常").get("total").asLong()).isEqualTo(1L);
        assertThat(listData("keyword", "ITX1-994502").get("total").asLong()).isEqualTo(1L);
        assertThat(listData("keyword", "close_paid_order").get("total").asLong()).isEqualTo(1L);
        assertThat(listData("keyword", String.valueOf(PLAN_C)).get("total").asLong()).isEqualTo(1L);
        assertThat(listData("riskLevel", "2").get("total").asLong()).isEqualTo(1L);
        assertThat(listData("riskLevel", "0").get("total").asLong()).isEqualTo(1L);
        assertThat(listData("status", "11").get("total").asLong()).isEqualTo(1L);
        assertThat(listData("incidentNo", "INC-ITX1-002").get("total").asLong()).isEqualTo(1L);

        JsonNode page = listData("pageNum", "2", "pageSize", "1");
        assertThat(page.get("total").asLong()).isEqualTo(3L);
        assertThat(page.get("list").size()).isEqualTo(1);
        assertThat(page.get("list").get(0).get("id").asLong()).isEqualTo(PLAN_B);

        for (String[] bad : new String[][]{
                {"domain", "Z", "REPAIR_PLAN_DOMAIN_INVALID"},
                {"domain", "a", "REPAIR_PLAN_DOMAIN_INVALID"},
                {"keyword", "x".repeat(65), "REPAIR_PLAN_KEYWORD_INVALID"},
                {"riskLevel", "4", "REPAIR_PLAN_RISK_LEVEL_INVALID"},
                {"riskLevel", "abc", "REPAIR_PLAN_RISK_LEVEL_INVALID"},
                {"riskLevel", "", "REPAIR_PLAN_RISK_LEVEL_INVALID"}}) {
            MvcResult r = mockMvc.perform(get("/ops/repair-plans").param(bad[0], bad[1]))
                    .andExpect(status().isBadRequest()).andReturn();
            JsonNode body = MAPPER.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(body.get("code").asLong()).as(bad[0] + "=" + bad[1] + " code").isEqualTo(400L);
            assertThat(body.get("message").asText()).as(bad[0] + "=" + bad[1] + " message").startsWith(bad[2]);
        }

        MvcResult rejected = mockMvc.perform(get("/ops/repair-plans").param("pageSize", "101"))
                .andExpect(status().isOk()).andReturn();
        JsonNode rejectedBody = MAPPER.readTree(rejected.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(rejectedBody.get("code").asLong()).as("入参守卫 code").isEqualTo(404L);
        assertThat(rejectedBody.get("message").asText()).contains("pageSize 必须在 1~100 之间");
    }

    @Test
    @DisplayName("详情：顶层上下文、命令摘要与 challenge 同源、dry_run_supported 唯一来源、旧 plan 对象保留")
    void detailShipsContextAndSharedCommandSummary() throws Exception {
        JsonNode a = detailData(PLAN_A);
        assertThat(a.path("plan").path("id").asLong()).isEqualTo(PLAN_A);
        assertThat(a.path("plan").path("incident_status").asInt()).isEqualTo(2);
        assertThat(a.path("plan").path("action").asText()).isEqualTo("reconcile_order_payment");
        assertThat(a.path("domain").asText()).isEqualTo("A");
        assertThat(a.path("incident_title").asText()).isEqualTo("ITX1-支付对账异常");
        assertThat(a.path("incident_severity").asInt()).isEqualTo(1);
        assertThat(a.path("incident_status").asInt()).isEqualTo(2);
        assertThat(a.path("order_id").asLong()).isEqualTo(ORDER_A);
        assertThat(a.path("order_sn").asText()).isEqualTo("ITX1-994501");
        assertThat(a.path("approved_at").isNull()).isTrue();
        assertThat(a.path("latest_execution_id").asLong()).isEqualTo(EXEC_A);
        assertThat(a.path("latest_execution_status").asInt()).isEqualTo(2);
        assertThat(a.path("latest_execution_outcome_code").isNull()).isTrue();
        assertThat(a.path("latest_execution_finished_at").isNull()).isTrue();
        assertThat(a.path("dry_run_supported").asBoolean()).isTrue();
        assertThat(a.path("status_history").size()).isEqualTo(1);
        assertThat(a.path("command_digest").asText()).isEqualTo(FULL_DIGEST.substring(0, 8));
        assertThat(a.path("command_summary").path("action").asText()).isEqualTo("reconcile_order_payment");
        assertThat(a.path("command_summary").path("order_id").asText()).isEqualTo(String.valueOf(ORDER_A));
        assertThat(a.path("command_summary").path("order_sn").asText()).isEqualTo("ITX1-994501");
        assertThat(a.path("command_summary").path("amount").asText()).isEqualTo("199.00");
        assertThat(a.path("command_summary").path("currency").asText()).isEqualTo("CNY");
        assertThat(a.path("command_summary").path("preconditions").size()).isEqualTo(1);

        MvcResult challengeResult = mockMvc.perform(get("/ops/repair-plans/" + PLAN_A + "/approval-challenge"))
                .andExpect(status().isOk()).andReturn();
        JsonNode challenge = MAPPER.readTree(challengeResult.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
        assertThat(a.path("command_digest").asText()).as("详情摘要与审批挑战同源")
                .isEqualTo(challenge.path("command_digest").asText());
        assertThat(a.path("command_summary")).as("详情命令摘要与审批挑战同形")
                .isEqualTo(challenge.path("command_summary"));

        JsonNode b = detailData(PLAN_B);
        assertThat(b.path("domain").asText()).isEqualTo("B");
        assertThat(b.path("approved_at").asText()).contains("2026-12-17");
        assertThat(b.path("latest_execution_id").asLong()).isEqualTo(EXEC_B);
        assertThat(b.path("latest_execution_status").asInt()).isEqualTo(4);
        assertThat(b.path("latest_execution_outcome_code").asText()).isEqualTo("RECONCILED");
        assertThat(b.path("latest_execution_finished_at").asText()).contains("2026-12-17");
        assertThat(b.path("dry_run_supported").asBoolean()).isTrue();

        JsonNode c = detailData(PLAN_C);
        assertThat(c.path("latest_execution_id").isNull()).isTrue();
        assertThat(c.path("dry_run_supported").asBoolean()).as("replay_es_sync_failure 不在支持集").isFalse();

        JsonNode eventList = MAPPER.readTree(mockMvc.perform(get("/ops/incidents").param("keyword", "INC-ITX1-001"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("list");
        assertThat(eventList.get(0).path("domain").asText()).as("事件读口与计划读口同一有效域表达式").isEqualTo("A");
    }


    @Test
    @DisplayName("Y-P2 队列计数：summary 全局计数（全 11 状态键）、不按当前页；stage 服务端筛选与非法值 400")
    void summaryShipsGlobalCountsAndStageFilter() throws Exception {
        JsonNode s = summaryData();
        assertThat(s.path("total").asLong()).isEqualTo(3L);
        assertThat(s.path("status_counts").path("1").isInt()).isTrue();
        assertThat(s.path("status_counts").path("3").asInt()).isEqualTo(1);
        assertThat(s.path("status_counts").path("7").asInt()).isEqualTo(1);
        assertThat(s.path("status_counts").path("11").asInt()).isEqualTo(1);
        assertThat(s.path("status_counts").size()).isEqualTo(11);
        assertThat(s.path("pending_human").asInt()).isEqualTo(1);
        assertThat(s.path("pending_my_action").asInt()).isEqualTo(1);
        assertThat(s.path("in_progress").asInt()).isEqualTo(0);
        assertThat(s.path("finished").asInt()).isEqualTo(2);

        JsonNode a = summaryData("domain", "A");
        assertThat(a.path("total").asLong()).isEqualTo(2L);
        assertThat(a.path("pending_my_action").asInt()).isEqualTo(1);
        assertThat(a.path("finished").asInt()).isEqualTo(1);

        assertThat(listData("stage", "pending_my_action").path("total").asLong()).isEqualTo(1L);
        assertThat(listData("stage", "pending_my_action").path("list").get(0).path("id").asLong()).isEqualTo(PLAN_A);
        assertThat(listData("stage", "finished").path("total").asLong()).isEqualTo(2L);
        assertThat(listData("stage", "waiting_approval").path("total").asLong()).isEqualTo(1L);
        assertThat(listData("stage", "in_progress").path("total").asLong()).isEqualTo(0L);

        MvcResult invalid = mockMvc.perform(get("/ops/repair-plans").param("stage", "bogus"))
                .andExpect(status().isBadRequest()).andReturn();
        JsonNode invalidBody = MAPPER.readTree(invalid.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(invalidBody.path("code").asLong()).isEqualTo(400L);
        assertThat(invalidBody.path("message").asText()).startsWith("REPAIR_PLAN_STAGE_INVALID");
    }

    @Test
    @DisplayName("Y-P2 详情：diagnosis_run 对象按事件运行取最近一条、无来源为 null；created 与 status_history 分开")
    void detailShipsDiagnosisRunAndCreatedNode() throws Exception {
        JsonNode a = detailData(PLAN_A);
        JsonNode run = a.path("diagnosis_run");
        assertThat(run.path("run_id").asLong()).isEqualTo(RUN_A);
        assertThat(run.path("status").asInt()).isEqualTo(3);
        assertThat(run.path("status_label").asText()).isEqualTo("诊断完成");
        assertThat(run.path("create_time").isNull()).isFalse();

        JsonNode created = a.path("created");
        assertThat(created.path("created_by").asText()).isEqualTo("agent");
        assertThat(created.path("create_time").isNull()).isFalse();
        assertThat(created.path("initial_status").asInt()).isEqualTo(1);
        assertThat(created.path("initial_status_label").asText()).isEqualTo("计划已就绪");

        JsonNode b = detailData(PLAN_B);
        assertThat(b.has("diagnosis_run") && b.path("diagnosis_run").isNull()).isTrue();
        JsonNode c = detailData(PLAN_C);
        assertThat(c.path("status_history").size()).isEqualTo(0);
        assertThat(c.path("created").path("created_by").asText()).isEqualTo("agent");
    }

    @Test
    @DisplayName("Y-P2 详情：next_step 与 actions（状态/资格/职责分离、中文原因、prerequisite）")
    void detailShipsNextStepAndActions() throws Exception {
        JsonNode a = detailData(PLAN_A);
        assertThat(a.path("next_step").path("code").asText()).isEqualTo("APPROVE");
        assertThat(a.path("next_step").path("label").asText()).isEqualTo("待你核对后批准");
        JsonNode actions = a.path("actions");
        assertThat(actions.size()).isEqualTo(5);
        assertThat(actionByCode(actions, "precheck").path("enabled").asBoolean()).isTrue();
        JsonNode approve = actionByCode(actions, "approve");
        assertThat(approve.path("enabled").asBoolean()).isTrue();
        assertThat(approve.path("prerequisite").asText()).isEqualTo("approval_challenge");
        assertThat(actionByCode(actions, "reject").path("prerequisite").asText()).isEqualTo("approval_challenge");
        JsonNode execute = actionByCode(actions, "execute");
        assertThat(execute.path("enabled").asBoolean()).isFalse();
        assertThat(execute.path("prerequisite").asText()).isEqualTo("precheck");
        assertThat(execute.path("reason").asText()).contains("尚未批准");

        JsonNode b = detailData(PLAN_B);
        assertThat(b.path("next_step").path("code").asText()).isEqualTo("DONE");
        assertThat(actionByCode(b.path("actions"), "execute").path("enabled").asBoolean()).isFalse();
        assertThat(actionByCode(b.path("actions"), "approve").path("enabled").asBoolean()).isFalse();
        assertThat(actionByCode(b.path("actions"), "approve").path("reason").asText()).isEqualTo("当前不在待审批状态");
    }
}
