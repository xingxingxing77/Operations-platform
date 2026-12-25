package com.dev.mall.it;

import com.dev.mall.admin.merchant.account.security.StpMerchantUtil;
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
 * W-P1 诊断运行列表接口的集成测试：
 * <ul>
 *   <li>按事件列表 {@code GET /ops/incidents/{incidentNo}/diagnoses} 行补 step_count / duration_ms；</li>
 *   <li>全局列表 {@code GET /ops/diagnoses} 的筛选、分页、排序、空页与按事件口径一致；</li>
 *   <li>step_count 只数 event_class=1 普通事件，event_class=2 账务事件不混入；</li>
 *   <li>未终态 duration_ms 为 null，终态取 finished_at - create_time 毫秒差；</li>
 *   <li>status 非法 400 OPS_RUN_STATUS_INVALID；未登录 401、商家令牌 403；pageSize=101 被入参守卫拒绝。</li>
 * </ul>
 *
 * <p>夹具使用 997_421 / 997_422 保留号段；@BeforeEach 建两事件三运行，@AfterEach 删净并回读为零。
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
class OpsDiagnosisListIT {

    private static final long INCIDENT_A = 997_421L;
    private static final long INCIDENT_B = 997_422L;
    private static final String NO_A = "INC-ITW1-A-0001";
    private static final String NO_B = "INC-ITW1-B-0001";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long IT_MERCHANT_ID = 998_999_311L;

    @Autowired
    private MockMvc mockMvc;

    private long runDoneA;
    private long runRunningA;
    private long runDoneB;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
        seedIncident(INCIDENT_A, NO_A, "A1:997421:oms_order");
        seedIncident(INCIDENT_B, NO_B, "A2:997422:oms_order");
        // A 的两个 run 共用 create_time，用来证明排序在时间相同时按 id DESC 兜底
        runDoneA = seedRun(INCIDENT_A, 3, "2026-12-17 10:00:00", "2026-12-17 10:00:05", "it-w1-model-a");
        runRunningA = seedRun(INCIDENT_A, 2, "2026-12-17 10:00:00", null, "it-w1-model-b");
        runDoneB = seedRun(INCIDENT_B, 3, "2026-12-16 09:00:00", "2026-12-16 09:00:01", "it-w1-model-c");

        // runDoneA：3 条普通事件 + 1 条账务事件（event_class=2），步数只算 3
        seedEvent(runDoneA, 1, "run_queued", "2026-12-17 10:00:00");
        seedEvent(runDoneA, 2, "agent.started", "2026-12-17 10:00:01");
        seedEvent(runDoneA, 3, "run_completed", "2026-12-17 10:00:05");
        seedBudgetEvent(runDoneA, 4);
        // runRunningA：1 条普通事件；runDoneB：2 条普通事件
        seedEvent(runRunningA, 1, "run_queued", "2026-12-17 10:00:00");
        seedEvent(runDoneB, 1, "run_queued", "2026-12-16 09:00:00");
        seedEvent(runDoneB, 2, "run_completed", "2026-12-16 09:00:00");
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_run WHERE incident_id IN (" + INCIDENT_A + "," + INCIDENT_B + ")"))
                .as("ops_diagnosis_run 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_event WHERE run_id IN ("
                + "SELECT id FROM ops_diagnosis_run WHERE incident_id IN (" + INCIDENT_A + "," + INCIDENT_B + "))"))
                .as("ops_diagnosis_event 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE id IN (" + INCIDENT_A + "," + INCIDENT_B + ")"))
                .as("ops_incident 残留").isZero();
    }

    // ------------------------------------------------------------------ 步数 / 时长口径

    @Test
    @DisplayName("按事件列表：步数只数 event_class=1；终态毫秒差正确；未终态 duration_ms 为 null")
    void incidentDiagnosesCountOrdinaryEventsAndDuration() throws Exception {
        JsonNode rowsA = dataOf(mockMvc.perform(get("/ops/incidents/" + NO_A + "/diagnoses"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn());
        assertThat(rowsA).as("A 事件下两个 run").hasSize(2);

        JsonNode done = findRow(rowsA, runDoneA);
        assertThat(done).as("终态 run 行").isNotNull();
        assertThat(done.path("id").asLong()).isEqualTo(runDoneA);
        assertThat(done.path("status").asInt()).as("原始状态存储值不变").isEqualTo(3);
        assertThat(done.path("model_version").asText()).isEqualTo("it-w1-model-a");
        assertThat(done.path("step_count").asInt()).as("3 条 event_class=1，不含 event_class=2 账务事件").isEqualTo(3);
        assertThat(done.path("duration_ms").asLong()).as("finished_at - create_time = 5 秒").isEqualTo(5000L);

        JsonNode running = findRow(rowsA, runRunningA);
        assertThat(running).as("运行中 run 行").isNotNull();
        assertThat(running.path("status").asInt()).isEqualTo(2);
        assertThat(running.path("step_count").asInt()).isEqualTo(1);
        assertThat(running.has("duration_ms")).as("duration_ms 键必须存在").isTrue();
        assertThat(running.get("duration_ms").isNull()).as("未终态 duration_ms 必须为 null（⛔ 补 0）").isTrue();

        JsonNode rowsB = dataOf(mockMvc.perform(get("/ops/incidents/" + NO_B + "/diagnoses"))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(rowsB).hasSize(1);
        assertThat(rowsB.get(0).path("step_count").asInt()).isEqualTo(2);
        assertThat(rowsB.get(0).path("duration_ms").asLong()).isEqualTo(1000L);
    }

    @Test
    @DisplayName("全局列表：两事件下 3 个 run；step_count/duration_ms/model_version 与按事件接口一致")
    void globalListMatchesIncidentList() throws Exception {
        JsonNode perIncidentA = dataOf(mockMvc.perform(get("/ops/incidents/" + NO_A + "/diagnoses"))
                .andExpect(status().isOk()).andReturn());
        JsonNode perIncidentB = dataOf(mockMvc.perform(get("/ops/incidents/" + NO_B + "/diagnoses"))
                .andExpect(status().isOk()).andReturn());

        JsonNode pageA = dataOf(mockMvc.perform(get("/ops/diagnoses").param("incidentNo", NO_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.pageNum").value(1))
                .andExpect(jsonPath("$.data.pageSize").value(20))
                .andExpect(jsonPath("$.data.totalPage").value(1))
                .andExpect(jsonPath("$.data.list.length()").value(2))
                .andReturn());
        JsonNode pageB = dataOf(mockMvc.perform(get("/ops/diagnoses").param("incidentNo", NO_B))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andReturn());

        for (JsonNode row : pageA.path("list")) {
            long runId = row.path("run_id").asLong();
            JsonNode incidentRow = findRow(perIncidentA, runId);
            assertThat(incidentRow).as("全局列表行必须能在按事件列表找到 run=" + runId).isNotNull();
            assertThat(row.path("id").asLong()).as("兼容键 id 与 run_id 同值").isEqualTo(runId);
            assertThat(row.path("incident_id").asLong()).isEqualTo(INCIDENT_A);
            assertThat(row.path("incident_no").asText()).isEqualTo(NO_A);
            assertThat(row.path("status").asInt()).isEqualTo(incidentRow.path("status").asInt());
            assertThat(row.path("model_version").asText()).isEqualTo(incidentRow.path("model_version").asText());
            assertThat(row.path("step_count").asInt()).as("全局与按事件 step_count 一致")
                    .isEqualTo(incidentRow.path("step_count").asInt());
            assertDurationSame(row.path("duration_ms"), incidentRow.path("duration_ms"));
            assertThat(row.path("create_time").isMissingNode()).isFalse();
            assertThat(row.has("finished_at")).isTrue();
        }
        JsonNode globalDoneB = pageB.path("list").get(0);
        assertThat(globalDoneB.path("run_id").asLong()).isEqualTo(runDoneB);
        assertThat(globalDoneB.path("step_count").asInt()).isEqualTo(perIncidentB.get(0).path("step_count").asInt());
        assertThat(globalDoneB.path("duration_ms").asLong()).isEqualTo(perIncidentB.get(0).path("duration_ms").asLong());
        assertThat(globalDoneB.path("model_version").asText())
                .isEqualTo(perIncidentB.get(0).path("model_version").asText());
    }

    // ------------------------------------------------------------------ 排序 / 筛选 / 分页 / 空页

    @Test
    @DisplayName("全局列表：incidentNo/status 过滤、create_time DESC + id DESC 排序、分页边界与空页")
    void globalListFiltersSortsAndPaginates() throws Exception {
        // 排序：A 的两个 run create_time 相同，id 大的 runRunningA 在前
        JsonNode allA = dataOf(mockMvc.perform(get("/ops/diagnoses").param("incidentNo", NO_A))
                .andExpect(status().isOk()).andReturn());
        assertThat(allA.path("list").get(0).path("run_id").asLong()).isEqualTo(runRunningA);
        assertThat(allA.path("list").get(1).path("run_id").asLong()).isEqualTo(runDoneA);

        // 分页边界：pageSize=1 逐页取，第三页越界为空 list 但 total 仍为 2
        JsonNode page1 = dataOf(mockMvc.perform(get("/ops/diagnoses")
                        .param("incidentNo", NO_A).param("pageNum", "1").param("pageSize", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.totalPage").value(2))
                .andExpect(jsonPath("$.data.pageSize").value(1))
                .andExpect(jsonPath("$.data.list.length()").value(1))
                .andReturn());
        assertThat(page1.path("list").get(0).path("run_id").asLong()).isEqualTo(runRunningA);
        JsonNode page2 = dataOf(mockMvc.perform(get("/ops/diagnoses")
                        .param("incidentNo", NO_A).param("pageNum", "2").param("pageSize", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.list.length()").value(1))
                .andReturn());
        assertThat(page2.path("list").get(0).path("run_id").asLong()).isEqualTo(runDoneA);
        mockMvc.perform(get("/ops/diagnoses")
                        .param("incidentNo", NO_A).param("pageNum", "3").param("pageSize", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.list.length()").value(0));

        // status 过滤：状态名与存储值等价，且可与 incidentNo 联合使用
        mockMvc.perform(get("/ops/diagnoses").param("incidentNo", NO_A).param("status", "DONE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.list[0].run_id").value((int) runDoneA));
        mockMvc.perform(get("/ops/diagnoses").param("incidentNo", NO_A).param("status", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.list[0].run_id").value((int) runDoneA));
        mockMvc.perform(get("/ops/diagnoses").param("incidentNo", NO_A).param("status", "RUNNING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.list[0].run_id").value((int) runRunningA));

        // 空结果：无匹配事件号 / 状态无匹配都返回空页，不是 404
        mockMvc.perform(get("/ops/diagnoses").param("incidentNo", "INC-ITW1-NO-SUCH"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.totalPage").value(0))
                .andExpect(jsonPath("$.data.list.length()").value(0));
        mockMvc.perform(get("/ops/diagnoses").param("incidentNo", NO_B).param("status", "RUNNING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.list.length()").value(0));
    }

    @Test
    @DisplayName("非法 status ⇒ 400 OPS_RUN_STATUS_INVALID")
    void invalidStatusIsRejected() throws Exception {
        mockMvc.perform(get("/ops/diagnoses").param("status", "BOGUS"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("OPS_RUN_STATUS_INVALID")));
        mockMvc.perform(get("/ops/diagnoses").param("status", "99"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("OPS_RUN_STATUS_INVALID")));
    }

    // ------------------------------------------------------------------ 鉴权 / 入参守卫

    @Test
    @DisplayName("未登录走后台鉴权 401；商家令牌走跨面 403 MERCHANT_REALM_FORBIDDEN")
    void authenticationAndRealmAreEnforced() throws Exception {
        MvcResult anonymous = mockMvc.perform(get("/ops/diagnoses")
                        .header("Authorization", "Bearer not-a-real-admin-token"))
                .andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
        assertThat(anonymous.getResponse().getContentAsString()).contains("缺少后台登录态");

        String merchantToken = StpMerchantUtil.stpLogic.createLoginSession(IT_MERCHANT_ID);
        try {
            MvcResult merchant = mockMvc.perform(get("/ops/diagnoses")
                            .header("Authorization", "Bearer " + merchantToken))
                    .andReturn();
            assertThat(merchant.getResponse().getStatus()).isEqualTo(403);
            assertThat(merchant.getResponse().getContentAsString()).contains("MERCHANT_REALM_FORBIDDEN");
        } finally {
            StpMerchantUtil.stpLogic.logout(IT_MERCHANT_ID);
        }
    }

    @Test
    @DisplayName("pageSize=101 被 RequestParamGuardInterceptor 拒绝（code 404、固定文案）")
    void pageSizeOverLimitIsRejectedByGuard() throws Exception {
        MvcResult rejected = mockMvc.perform(get("/ops/diagnoses").param("pageSize", "101"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value(containsString("pageSize 必须在 1~100 之间")))
                .andReturn();
        assertThat(rejected.getResponse().getContentAsString()).contains("pageSize 必须在 1~100 之间");
    }

    // ------------------------------------------------------------------ helpers

    private static JsonNode dataOf(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsString()).get("data");
    }

    private static JsonNode findRow(JsonNode rows, long runId) {
        List<JsonNode> matches = new ArrayList<>();
        for (JsonNode row : rows) {
            long id = row.has("run_id") ? row.path("run_id").asLong() : row.path("id").asLong();
            if (id == runId) {
                matches.add(row);
            }
        }
        assertThat(matches).as("同一列表内 run_id 唯一").hasSizeLessThanOrEqualTo(1);
        return matches.isEmpty() ? null : matches.get(0);
    }

    private static void assertDurationSame(JsonNode global, JsonNode incident) {
        if (incident.isNull()) {
            assertThat(global.isNull()).as("按事件为 null 时全局也必须为 null").isTrue();
        } else {
            assertThat(global.asLong()).isEqualTo(incident.asLong());
        }
    }

    private static void seedIncident(long id, String no, String fingerprint) {
        update("INSERT INTO ops_incident (id, incident_no, fingerprint, type, severity, status, order_id,"
                + " order_sn, title, detected_at, last_seen_at, detect_count) VALUES (" + id + ", '" + no + "', '"
                + fingerprint + "', 'PAY_ORDER_MISMATCH', 2, 1, " + id + ", 'IT-W1-" + id + "',"
                + " 'IT W-P1 诊断列表夹具事件', NOW(), NOW(), 1)");
    }

    private static long seedRun(long incidentId, int status, String createTime, String finishedAt,
                                String modelVersion) {
        update("INSERT INTO ops_diagnosis_run (incident_id, status, create_time, finished_at, model_version)"
                + " VALUES (" + incidentId + ", " + status + ", '" + createTime + "', "
                + (finishedAt == null ? "NULL" : "'" + finishedAt + "'") + ", '" + modelVersion + "')");
        return scalar("SELECT MAX(id) FROM ops_diagnosis_run WHERE incident_id = " + incidentId);
    }

    private static void seedEvent(long runId, long seq, String type, String createTime) {
        update("INSERT INTO ops_diagnosis_event (run_id, seq, event_type, payload, create_time, event_class)"
                + " VALUES (" + runId + ", " + seq + ", '" + type + "', '{}', '" + createTime + "', 1)");
    }

    /** 账务事件 event_class=2 必须带齐四个账务字段（表上 CHECK ck_ops_diag_event_budget_full）。 */
    private static void seedBudgetEvent(long runId, long seq) {
        update("INSERT INTO ops_diagnosis_event (run_id, seq, event_type, payload, create_time, event_class,"
                + " reservation_id, budget_event_kind, price_table_version, fx_rate_version)"
                + " VALUES (" + runId + ", " + seq + ", 'budget_reserved', '{}', '2026-12-17 10:00:02', 2,"
                + " 'it-w1-resv-" + runId + "-" + seq + "', 1, 'it-w1-price-v1', 'it-w1-fx-v1')");
    }

    private static void removeFixtures() {
        update("DELETE FROM ops_diagnosis_event WHERE run_id IN"
                        + " (SELECT id FROM ops_diagnosis_run WHERE incident_id IN (" + INCIDENT_A + "," + INCIDENT_B + "))",
                "DELETE FROM ops_diagnosis_run WHERE incident_id IN (" + INCIDENT_A + "," + INCIDENT_B + ")",
                "DELETE FROM ops_incident WHERE id IN (" + INCIDENT_A + "," + INCIDENT_B + ")");
    }

    private static void update(String... sqls) {
        ItSql.update(sqls);
    }

    private static long scalar(String sql) {
        return ItSql.scalarLongOrMinusOne(sql);
    }
}
