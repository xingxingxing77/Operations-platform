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
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 异常事件列表读口 {@code GET /ops/incidents} 的 E-P1 字段与计数契约（集成测试）。
 *
 * <p>验证 {@code resolved_at} 与分页信封 {@code severity_counts} 的行为，而不是只看接口返回 200：
 * <ol>
 *   <li>四行不同严重度/状态/域的事件：{@code severity_counts} 四键恒在、缺档补 0、计数与夹具一致；</li>
 *   <li>带 {@code severity} 查询：{@code list}/{@code total} 只含该档，{@code severity_counts} 仍是四档全量；</li>
 *   <li>带 domain/status/keyword 查询：{@code severity_counts} 随这些条件收缩，且无 severity 筛选时总和等于 total；</li>
 *   <li>{@code resolved_at}：未终结行为 null；终结行列表/详情回读库内值；close 后回读库时间且列表/详情一致；</li>
 *   <li>越界页仍返回按筛选计算的 {@code severity_counts}（不因空页变全 0）；零结果筛选仍保留四键。</li>
 * </ol>
 *
 * <p>夹具号段 992_001~992_099（incident id）与 992_101~992_104（order_id），避开既有 991_xxx / 993_xxx 段；
 * {@code @BeforeEach} 先清理并自证该号段外本类之外没有同号段残留，{@code @AfterEach} 删净审计/证据/事件并回读为零。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-incident-list-token",
        "mall.ops.repair.precheck-secret=it-incident-list-precheck",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // /ops/** 位于 admin 登录守卫内，导入测试登录替身（与 OpsIncidentWriteIT 同做）
class OpsIncidentListIT {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long INCIDENT_BASE = 992_001L;
    private static final long ORDER_BASE = 992_101L;
    private static final long INCIDENT_END = INCIDENT_BASE + 99;
    private static final String ORDER_SEG = "992101,992102,992103,992104";
    private static final String FIXED_RESOLVED_AT = "2026-01-02 03:04:05";

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
        seedIncident(1, 1, 1, "A1", 1, "ITLIST-严重度一事件", "NULL");
        seedIncident(2, 2, 1, "A2", 1, "ITLIST-严重度二事件", "NULL");
        seedIncident(3, 2, 2, "B3", 2, "ITLIST-严重度二处理中", "NULL");
        seedIncident(4, 4, 4, "C4", 4, "ITLIST-严重度四已解决", "'" + FIXED_RESOLVED_AT + "'");
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE id NOT BETWEEN "
                + INCIDENT_BASE + " AND " + INCIDENT_END))
                .as("ops_incident 本号段之外的残留").isZero();
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE id BETWEEN "
                + INCIDENT_BASE + " AND " + INCIDENT_END)).as("ops_incident 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id BETWEEN "
                + INCIDENT_BASE + " AND " + INCIDENT_END)).as("审计残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident_evidence WHERE incident_id BETWEEN "
                + INCIDENT_BASE + " AND " + INCIDENT_END)).as("证据残留").isZero();
    }

    private static void removeFixtures() {
        update("DELETE FROM ops_audit_event WHERE incident_id IN"
                        + " (SELECT id FROM ops_incident WHERE id BETWEEN " + INCIDENT_BASE + " AND " + INCIDENT_END
                        + " OR order_id IN (" + ORDER_SEG + "))",
                "DELETE FROM ops_incident_evidence WHERE incident_id IN"
                        + " (SELECT id FROM ops_incident WHERE id BETWEEN " + INCIDENT_BASE + " AND " + INCIDENT_END
                        + " OR order_id IN (" + ORDER_SEG + "))",
                "DELETE FROM ops_incident WHERE id BETWEEN " + INCIDENT_BASE + " AND " + INCIDENT_END
                        + " OR order_id IN (" + ORDER_SEG + ")");
    }

    private void seedIncident(int seq, int severity, int status, String rulePrefix, int domainSeed,
                              String title, String resolvedAtSql) {
        long id = INCIDENT_BASE + seq;
        long orderId = ORDER_BASE + seq;
        update("INSERT INTO ops_incident (id, incident_no, fingerprint, type, severity, status, order_id,"
                + " order_sn, title, detected_at, last_seen_at, detect_count, resolved_at, source)"
                + " VALUES (" + id + ", 'INC-ITLIST-00" + seq + "', '" + rulePrefix + ":" + orderId + ":oms_order',"
                + " 'ITLIST_TYPE_" + domainSeed + "', " + severity + ", " + status + ", " + orderId
                + ", 'ITLIST-99210" + seq + "', '" + title + "', NOW(), NOW(), 1, " + resolvedAtSql + ", 1)");
    }

    @Test
    @DisplayName("①全量查询：severity_counts 四键齐且缺档补 0，list 行带 resolved_at，排序仍按 id 倒序")
    void listCarriesResolvedAtAndFourSeverityCounts() throws Exception {
        JsonNode data = listData();

        assertThat(data.get("total").asLong()).as("四行夹具").isEqualTo(4L);
        assertThat(data.get("totalPage").asInt()).isEqualTo(1);
        JsonNode counts = data.get("severity_counts");
        assertThat(counts.size()).as("四键恒在").isEqualTo(4);
        assertThat(counts.get("1").asLong()).as("1 档 1 行").isEqualTo(1L);
        assertThat(counts.get("2").asLong()).as("2 档 2 行").isEqualTo(2L);
        assertThat(counts.get("3").asLong()).as("缺档补 0 而非省略").isZero();
        assertThat(counts.get("4").asLong()).as("4 档 1 行").isEqualTo(1L);

        JsonNode rows = data.get("list");
        assertThat(rows.size()).isEqualTo(4);
        for (JsonNode row : rows) {
            assertThat(row.has("resolved_at")).as("列表行必须带 resolved_at：" + row).isTrue();
            assertThat(row.has("owner_admin_id")).as("列表行必须带 owner_admin_id：" + row).isTrue();
            assertThat(row.has("owner_username")).as("列表行必须带 owner_username：" + row).isTrue();
            assertThat(row.has("owner_nick_name")).as("列表行必须带 owner_nick_name：" + row).isTrue();
            assertThat(row.get("owner_admin_id").isNull()).as("未指派 ⇒ 负责人三字段为 null").isTrue();
        }
        assertThat(rows.get(0).get("incident_no").asText()).as("ORDER BY i.id DESC").isEqualTo("INC-ITLIST-004");
        assertThat(rows.get(3).get("incident_no").asText()).as("ORDER BY i.id DESC").isEqualTo("INC-ITLIST-001");
    }

    @Test
    @DisplayName("②带 severity=1：list/total 只含 P0，但 severity_counts 仍是四档全量")
    void severityFilterDoesNotShrinkSeverityCounts() throws Exception {
        JsonNode data = listData("severity", "1");

        assertThat(data.get("total").asLong()).as("total 仍按含 severity 的筛选").isEqualTo(1L);
        assertThat(data.get("list").size()).isEqualTo(1);
        assertThat(data.get("list").get(0).get("severity").asInt()).isEqualTo(1);
        JsonNode counts = data.get("severity_counts");
        assertThat(counts.get("1").asLong()).isEqualTo(1L);
        assertThat(counts.get("2").asLong()).as("severity 筛选不收缩计数").isEqualTo(2L);
        assertThat(counts.get("3").asLong()).isZero();
        assertThat(counts.get("4").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("③domain/status/keyword 筛选：计数随条件收缩，且与 list 总数自洽")
    void otherFiltersShrinkSeverityCounts() throws Exception {
        JsonNode byDomain = listData("domain", "A");
        assertThat(byDomain.get("total").asLong()).isEqualTo(2L);
        assertCounts(byDomain.get("severity_counts"), 1, 1, 0, 0);
        assertThat(sum(byDomain.get("severity_counts"))).isEqualTo(byDomain.get("total").asLong());

        JsonNode byStatus = listData("status", "1");
        assertThat(byStatus.get("total").asLong()).isEqualTo(2L);
        assertCounts(byStatus.get("severity_counts"), 1, 1, 0, 0);
        assertThat(sum(byStatus.get("severity_counts"))).isEqualTo(byStatus.get("total").asLong());

        JsonNode byKeyword = listData("keyword", "ITLIST-严重度四已解决");
        assertThat(byKeyword.get("total").asLong()).isEqualTo(1L);
        assertCounts(byKeyword.get("severity_counts"), 0, 0, 0, 1);
        assertThat(sum(byKeyword.get("severity_counts"))).isEqualTo(byKeyword.get("total").asLong());
    }

    @Test
    @DisplayName("④resolved_at：未终结 null；终结行列表/详情回读库值；close 后回读库时间")
    void resolvedAtIsNullForActiveAndReadBackAfterResolveAndClose() throws Exception {
        JsonNode active = listData("keyword", "ITLIST-严重度一事件").get("list").get(0);
        assertThat(active.has("resolved_at")).isTrue();
        assertThat(active.get("resolved_at").isNull()).as("未终结行 resolved_at=null").isTrue();
        JsonNode activeDetail = detail("INC-ITLIST-001").get("incident");
        assertThat(activeDetail.has("resolved_at")).isTrue();
        assertThat(activeDetail.get("resolved_at").isNull()).as("详情未终结行 resolved_at=null").isTrue();

        JsonNode resolved = listData("keyword", "ITLIST-严重度四已解决").get("list").get(0);
        assertThat(localSeconds(resolved.get("resolved_at").asText()))
                .as("列表回读固定 resolved_at").isEqualTo("2026-01-02T03:04:05");
        JsonNode resolvedDetail = detail("INC-ITLIST-004").get("incident");
        assertThat(localSeconds(resolvedDetail.get("resolved_at").asText()))
                .as("详情回读固定 resolved_at").isEqualTo("2026-01-02T03:04:05");

        update("UPDATE ops_incident SET status = 4, resolved_at = NULL WHERE incident_no = 'INC-ITLIST-004'");
        String closeBody = mockMvc.perform(post("/ops/incidents/INC-ITLIST-004/close")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"ITLIST 关单回读 resolved_at\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value(6))
                .andReturn().getResponse().getContentAsString();
        JsonNode closeData = JSON.readTree(closeBody).get("data");
        assertThat(closeData.has("resolved_at")).as("关单回读行带 resolved_at").isTrue();
        assertThat(closeData.get("resolved_at").isNull()).as("close 后 resolved_at 非空").isFalse();

        String dbResolvedAt = text("SELECT DATE_FORMAT(resolved_at, '%Y-%m-%dT%H:%i:%s') FROM ops_incident"
                + " WHERE incident_no = 'INC-ITLIST-004'");
        assertThat(localSeconds(closeData.get("resolved_at").asText()))
                .as("关单回读 resolved_at 与库时间一致").isEqualTo(dbResolvedAt);
        assertThat(localSeconds(listData("keyword", "ITLIST-严重度四已解决")
                .get("list").get(0).get("resolved_at").asText()))
                .as("关单后列表回读同一 resolved_at").isEqualTo(dbResolvedAt);
        assertThat(localSeconds(detail("INC-ITLIST-004").get("incident").get("resolved_at").asText()))
                .as("关单后详情回读同一 resolved_at").isEqualTo(dbResolvedAt);
    }

    @Test
    @DisplayName("⑤越界页：list=[]，severity_counts 仍按筛选输出；零结果筛选仍返回四个 0 键")
    void outOfRangePageKeepsFilteredCountsAndZeroResultKeepsFourKeys() throws Exception {
        JsonNode data = listData("domain", "A", "pageNum", "99", "pageSize", "20");
        assertThat(data.get("list").size()).as("越界页 list 为空").isZero();
        assertThat(data.get("total").asLong()).as("total 不受页码影响").isEqualTo(2L);
        assertThat(data.get("totalPage").asInt()).isEqualTo(1);
        assertCounts(data.get("severity_counts"), 1, 1, 0, 0);

        JsonNode empty = listData("status", "999");
        assertThat(empty.get("total").asLong()).isZero();
        assertThat(empty.get("list").size()).isZero();
        JsonNode counts = empty.get("severity_counts");
        assertThat(counts.size()).as("零结果也保留四键").isEqualTo(4);
        assertCounts(counts, 0, 0, 0, 0);
    }

    // ---------------- 辅助方法 ----------------

    private JsonNode listData(String... kv) throws Exception {
        MockHttpServletRequestBuilder request = get("/ops/incidents");
        for (int i = 0; i < kv.length; i += 2) {
            request = request.param(kv[i], kv[i + 1]);
        }
        String body = mockMvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
        return JSON.readTree(body).get("data");
    }

    private JsonNode detail(String incidentNo) throws Exception {
        String body = mockMvc.perform(get("/ops/incidents/" + incidentNo))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
        return JSON.readTree(body).get("data");
    }

    private static void assertCounts(JsonNode counts, long c1, long c2, long c3, long c4) {
        assertThat(counts.size()).as("四键恒在").isEqualTo(4);
        assertThat(counts.get("1").asLong()).as("1 档计数").isEqualTo(c1);
        assertThat(counts.get("2").asLong()).as("2 档计数").isEqualTo(c2);
        assertThat(counts.get("3").asLong()).as("3 档计数").isEqualTo(c3);
        assertThat(counts.get("4").asLong()).as("4 档计数").isEqualTo(c4);
    }

    private static long sum(JsonNode counts) {
        return counts.get("1").asLong() + counts.get("2").asLong()
                + counts.get("3").asLong() + counts.get("4").asLong();
    }

    private static String localSeconds(String iso) {
        return iso.replace(' ', 'T').substring(0, 19);
    }

    private static void update(String... sqls) {
        ItSql.update(sqls);
    }

    private static long scalar(String sql) {
        return ItSql.scalarLongOrMinusOne(sql);
    }

    private static String text(String sql) {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) {
            throw new IllegalStateException("探针查询失败: " + sql, e);
        }
    }
}
