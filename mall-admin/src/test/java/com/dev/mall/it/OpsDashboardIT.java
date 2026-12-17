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

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 运维总览接口 {@code GET /ops/dashboard} 的行为契约。
 *
 * <p>本类验证的不是「返回了一个 JSON」，而是以下具体契约：
 * <ol>
 *   <li>六段键名齐（kpis / trend / type_distribution / service_health / repair_outcomes / recent）；</li>
 *   <li>{@code open_incidents} 只统计活动态 {1,2,3,5}（ESCALATED 属于活动集），不含任何终态；</li>
 *   <li>{@code repair_success_rate = VERIFIED ÷ (VERIFIED+FAILED)}：202 受理态、EXECUTING/VERIFYING/RECOVERING
 *       与 ESCALATED <b>都不进分母</b>；结果码 {@code ALREADY_PAID_OTHER}
 *       （他方完成，落 VERIFIED）计入成功分子；{@code not_effective}/{@code inconclusive} 仍不进；
 *       同屏返回 {@code total_terminal}，防止只看成功率显得过于乐观；</li>
 *   <li>时间窗口随 {@code range} 真实生效（同一组夹具在 24h／7d 两种取值下读数必须<b>不同</b>——不然窗口是假的）；</li>
 *   <li>{@code trend} 字段名是 {@code bucket}（不是 {@code date}），桶粒度随 range（24h⇒小时、7d⇒天）；</li>
 *   <li>{@code distWindow} <b>只</b>影响 {@code type_distribution} 与 {@code severity_distribution}：
 *       四档窗口各 12 桶、桶宽 5min/15min/30min/1h、空桶按 0 返回（不插值），且 {@code trend} 在四档窗口之间逐字不变；</li>
 *   <li>非法 {@code range}/{@code distWindow} ⇒ 结构化拒绝 + 稳定机器码（不能只回中文提示语）；</li>
 *   <li>{@code service_health} 拿不到读数 ⇒ {@code UNKNOWN}，且 {@code latency_ms}/{@code availability} 为
 *       null（不许编造健康值：0 与 99.9% 都是编的）；</li>
 *   <li>{@code recent} 每行五键齐（incident_no/title/severity/status/detected_at）。</li>
 * </ol>
 *
 * <p>时钟基准：窗口锚点一律取<b>数据库 NOW()</b>（宿主本地时间与容器 UTC 相差 8 小时，
 * 拿 {@code LocalDateTime.now()} 当锚点会让所有窗口断言在容器环境下静默错位）。夹具时间同样由数据库锚点推出来。
 * 桶归属断言用「哪个返回桶包含这条时间」而不是「第几个桶」，锚点跨分钟边界漂移不会造成误报。
 *
 * <p>夹具号段 993_0xx（incident）/ 993_1xx（plan）/ 993_2xx（execution 的 order_id）；
 * {@code @BeforeEach} 先断言「本号段之外 ops_incident / ops_repair_execution 零行」，
 * 确保全表聚合类指标（如 {@code open_incidents}）的前置成立；{@code @AfterEach} 清理夹具并回读为零。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        // 服务健康探测目标：it profile 下服务发现是关闭的 ⇒ 这枚目标必然「拿不到读数」⇒ 正好覆盖 UNKNOWN 分支
        "mall.ops.dashboard.services=it-unreachable-svc",
        "mall.internal.token=it-wo21-placeholder-not-a-secret",
        "mall.ops.repair.precheck-secret=it-wo21-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // /ops/** 位于 admin 登录守卫之内，需要挂测试用的登录替身（与 OpsTraceTimelineIT 相同做法）
class OpsDashboardIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter DB_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter ISO_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private static final long INCIDENT_BASE = 993_001L;
    private static final long EXEC_PLAN_BASE = 993_101L;
    private static final long EXEC_ORDER_BASE = 993_201L;
    private static final String SYNTH_TYPE = "IT_DASHBOARD_SYNTH";
    private static final String NOISE_TYPE = "PAY_ORDER_MISMATCH";

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
    }

    /** 时间锚点 = 数据库容器里的 NOW()（每次运行各取一次，夹具时间与断言期望同源） */
    private LocalDateTime anchor;
    /** 落进 5 分钟桶的那行（type_distribution 用）；桶归属按「返回桶里哪个包含它」定位，不靠序号 */
    private LocalDateTime synthAt;
    /** 本次运行期望的「今天」事件数：夹具里 detected_at >= 当日 00:00 的行数（跨零点运行也不会误报） */
    private long expectedOpenedToday;

    @BeforeEach
    void fixtures() {
        removeFixtures();
        anchor = dbNow().truncatedTo(ChronoUnit.MINUTES);
        LocalDateTime hourStart = anchor.truncatedTo(ChronoUnit.HOURS);
        synthAt = anchor.withMinute(anchor.getMinute() - (anchor.getMinute() % 5));
        LocalDate dayStart = anchor.toLocalDate();

        // id, status, type, detected_at, resolved_at（八行覆盖 incident 状态字典 1..7）
        seedIncident(1, 1, NOISE_TYPE, hourStart, null);
        seedIncident(2, 2, NOISE_TYPE, hourStart.minusHours(1), null);
        seedIncident(3, 3, NOISE_TYPE, hourStart.minusHours(2), null);
        seedIncident(4, 5, NOISE_TYPE, hourStart.minusHours(3), null);
        seedIncident(5, 4, NOISE_TYPE, hourStart.minusHours(3), hourStart);   // 处理时长 180 分钟
        seedIncident(6, 6, NOISE_TYPE, hourStart.minusHours(1), null);
        seedIncident(7, 7, NOISE_TYPE, hourStart.minusHours(2), hourStart);   // 120 分钟 ⇒ 平均 150
        seedIncident(8, 1, SYNTH_TYPE, synthAt, null);

        expectedOpenedToday = List.of(hourStart, hourStart.minusHours(1), hourStart.minusHours(2),
                        hourStart.minusHours(3), hourStart.minusHours(3), hourStart.minusHours(1),
                        hourStart.minusHours(2), synthAt)
                .stream().filter(t -> !t.isBefore(dayStart.atStartOfDay())).count();

        // 修复结果八行：4 VERIFIED×3（其中一行 outcome=ALREADY_PAID_OTHER，他方完成）
        //                + 5 FAILED×1 + 6 ESCALATED×2（三种结果码）+ 非终态×2
        seedExecution(1, 4, "RECONCILED", null);
        seedExecution(2, 4, "RECONCILED", null);
        seedExecution(3, 5, null, "PORTAL_CAS_MISS");
        // 「修好就算成功」：他方完成（幂等 no-op）落 VERIFIED(4) ⇒ 计入成功分子。
        //    这一行是判别项：若只数 RECONCILED，verified 会读 2，正确实现读 3。
        seedExecution(4, 4, "ALREADY_PAID_OTHER", null);
        seedExecution(5, 6, "NOT_EFFECTIVE", null);
        seedExecution(6, 6, "INCONCLUSIVE", null);
        seedExecution(7, 1, null, null);
        seedExecution(8, 2, null, null);
        // 第 9 行：已结算但在 24h 窗口之外（30 小时前）⇒ range=7d 才计数 ⇒ 用来验证「只统计窗口内」这条规则
        seedExecution(9, 4, "RECONCILED", null, anchor.minusHours(30));

        // 前置自证：全表统计只在「除本类夹具外没有其他数据」时才有效，否则 open_incidents 的绝对值不可信
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE id NOT BETWEEN "
                + INCIDENT_BASE + " AND " + (INCIDENT_BASE + 99))).as("ops_incident 本号段之外的残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id NOT BETWEEN "
                + EXEC_PLAN_BASE + " AND " + (EXEC_PLAN_BASE + 99))).as("ops_repair_execution 残留").isZero();
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE id BETWEEN "
                + INCIDENT_BASE + " AND " + (INCIDENT_BASE + 99))).as("ops_incident 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id BETWEEN "
                + EXEC_PLAN_BASE + " AND " + (EXEC_PLAN_BASE + 99))).as("ops_repair_execution 残留").isZero();
    }

    private static void removeFixtures() {
        update("DELETE FROM ops_repair_execution WHERE plan_id BETWEEN " + EXEC_PLAN_BASE + " AND " + (EXEC_PLAN_BASE + 99),
                "DELETE FROM ops_incident WHERE id BETWEEN " + INCIDENT_BASE + " AND " + (INCIDENT_BASE + 99));
    }

    private void seedIncident(int seq, int status, String type, LocalDateTime detectedAt, LocalDateTime resolvedAt) {
        seedIncident(seq, status, 2, type, detectedAt, resolvedAt);
    }

    private void seedIncident(int seq, int status, int severity, String type,
                              LocalDateTime detectedAt, LocalDateTime resolvedAt) {
        String resolved = resolvedAt == null ? "NULL" : "'" + DB_TS.format(resolvedAt) + "'";
        update("INSERT INTO ops_incident (id, incident_no, fingerprint, type, severity, status, order_id, order_sn,"
                + " title, detected_at, last_seen_at, detect_count, resolved_at, source)"
                + " VALUES (" + (INCIDENT_BASE + seq) + ", 'INC-ITWO21-" + UUID.randomUUID().toString().substring(0, 8)
                + "-" + seq + "', 'FP-ITWO21-" + seq + "', '" + type + "', " + severity + ", " + status + ", "
                + (EXEC_ORDER_BASE + seq) + ", 'IT-WO21-" + seq + "', 'IT 总览夹具事件 " + seq + "', '"
                + DB_TS.format(detectedAt) + "', '" + DB_TS.format(detectedAt) + "', 1, " + resolved + ", 1)");
    }

    private void seedExecution(int seq, int status, String outcomeCode, String errorCode) {
        seedExecution(seq, status, outcomeCode, errorCode, null);
    }

    private void seedExecution(int seq, int status, String outcomeCode, String errorCode, LocalDateTime finishedAt) {
        String finished = finishedAt == null ? "NOW()" : "'" + DB_TS.format(finishedAt) + "'";
        String outcome = outcomeCode == null ? "NULL" : "'" + outcomeCode + "'";
        String err = errorCode == null ? "NULL" : "'" + errorCode + "'";
        update("INSERT INTO ops_repair_execution (plan_id, plan_version, order_id, action, params_digest,"
                + " params_snapshot, idempotency_key, status, precheck_result, outcome_code, error_code, finished_at)"
                + " VALUES (" + (EXEC_PLAN_BASE + seq) + ", 1, " + (EXEC_ORDER_BASE + seq) + ", 'reconcile_order_payment',"
                + " REPEAT('a', 64), '{}', 'IT-WO21-" + seq + ":reconcile_order_payment:1', " + status + ", '{}', "
                + outcome + ", " + err + ", " + finished + ")");
    }

    // ---------------- 行为验证用例 ----------------

    @Test
    @DisplayName("①六段齐：kpis/trend/type_distribution/service_health/repair_outcomes/recent 一少就红（04 §A1）")
    void sixSectionsAreAllPresent() throws Exception {
        JsonNode data = dashboard(null, null);
        for (String key : List.of("kpis", "trend", "type_distribution", "service_health", "repair_outcomes", "recent")) {
            assertThat(data.has(key)).as("缺段 " + key).isTrue();
        }
        assertThat(data.get("kpis").isObject()).as("kpis 是对象").isTrue();
        assertThat(data.get("repair_outcomes").isObject()).as("repair_outcomes 是对象").isTrue();
        assertThat(data.get("trend").isArray()).as("trend 是数组").isTrue();
        assertThat(data.get("type_distribution").isArray()).as("type_distribution 是数组").isTrue();
        assertThat(data.get("service_health").isArray()).as("service_health 是数组").isTrue();
        assertThat(data.get("recent").isArray()).as("recent 是数组").isTrue();

        JsonNode kpis = data.get("kpis");
        for (String key : List.of("open_incidents", "opened_today", "repair_success_rate", "avg_handle_minutes")) {
            assertThat(kpis.has(key)).as("kpis 缺 " + key).isTrue();
        }
        JsonNode outcomes = data.get("repair_outcomes");
        for (String key : List.of("verified", "failed", "already_paid_other", "not_effective", "inconclusive",
                "total_terminal")) {
            assertThat(outcomes.has(key)).as("repair_outcomes 缺 " + key).isTrue();
        }
    }

    @Test
    @DisplayName("②open_incidents 只数活动态 {1,2,3,5}；opened_today 按当日 00:00 起算")
    void openIncidentsCountsActiveSetOnly() throws Exception {
        JsonNode kpis = dashboard(null, null).get("kpis");
        // 夹具七个状态行：1/2/3/5 各一 = 4；终态 4/6/7 三行 + SYNTH 那行（status=1）⇒ 活动集共 5
        assertThat(kpis.get("open_incidents").asInt()).as("活动集 {1,2,3,5} 共 5 行（含 SYNTH）").isEqualTo(5);
        assertThat(kpis.get("opened_today").asLong()).as("opened_today 随当日界").isEqualTo(expectedOpenedToday);
        assertThat(kpis.get("avg_handle_minutes").asDouble()).as("avg(resolved_at-detected_at)=150")
                .isCloseTo(150.0, org.assertj.core.data.Offset.offset(0.01));
    }

    @Test
    @DisplayName("③repair_success_rate = VERIFIED÷(VERIFIED+FAILED)：非终态与 ESCALATED 不入分母；他方完成计入成功分子")
    void repairSuccessRateDenominator() throws Exception {
        JsonNode data = dashboard("24h", null);
        JsonNode outcomes = data.get("repair_outcomes");
        assertThat(outcomes.get("verified").asLong()).isEqualTo(3L);
        assertThat(outcomes.get("failed").asLong()).isEqualTo(1L);
        // 他方完成仍单独列出（已计入 verified，两者不能相加）
        assertThat(outcomes.get("already_paid_other").asLong()).isEqualTo(1L);
        assertThat(outcomes.get("not_effective").asLong()).isEqualTo(1L);
        assertThat(outcomes.get("inconclusive").asLong()).isEqualTo(1L);
        // 终结量 = 状态 4/5/6 三种共 6 行（不是表内 9 行）⇒ 防止只看成功率显得乐观的防呆列
        assertThat(outcomes.get("total_terminal").asLong()).as("terminal = VERIFIED+FAILED+ESCALATED").isEqualTo(6L);
        assertThat(data.get("kpis").get("repair_success_rate").asDouble())
                .as("3/(3+1)：ESCALATED 两行既不入分子也不入分母")
                .isCloseTo(3.0 / 4.0, org.assertj.core.data.Offset.offset(1e-6));
    }

    @Test
    @DisplayName("④窗口随 range 生效：同一批夹具在 24h 与 7d 两档必须读出不同的 verified")
    void rangeWindowIsActuallyApplied() throws Exception {
        JsonNode d24 = dashboard("24h", null);
        JsonNode d7 = dashboard("7d", null);
        assertThat(d24.get("repair_outcomes").get("verified").asLong()).as("24h 档不含 30 小时前那行").isEqualTo(3L);
        assertThat(d7.get("repair_outcomes").get("verified").asLong()).as("7d 档含那一行").isEqualTo(4L);
        assertThat(d7.get("repair_outcomes").get("total_terminal").asLong()).isEqualTo(7L);
        assertThat(d7.get("kpis").get("repair_success_rate").asDouble())
                .as("4/(4+1)").isCloseTo(0.8, org.assertj.core.data.Offset.offset(1e-6));
    }

    @Test
    @DisplayName("⑤trend：字段名 bucket（⛔ 不是 date），24h⇒24 个每小时桶，7d⇒7 个每天桶")
    void trendBucketFieldAndGranularity() throws Exception {
        JsonNode hourly = dashboard("24h", null).get("trend");
        assertThat(hourly.size()).as("24h ⇒ 24 个小时桶").isEqualTo(24);
        for (JsonNode row : hourly) {
            assertThat(row.has("bucket")).as("桶字段名必须是 bucket").isTrue();
            assertThat(row.has("date")).as("⛔ 不许再叫 date").isFalse();
            assertThat(row.has("created")).isTrue();
            assertThat(row.has("resolved")).isTrue();
            assertThat(row.has("false_positive")).isTrue();
        }
        assertThat(ChronoUnit.HOURS.between(parseBucket(hourly.get(0).get("bucket").asText()),
                parseBucket(hourly.get(1).get("bucket").asText()))).as("相邻桶差 1 小时").isEqualTo(1L);

        // 事件归属：hourStart 那一桶 created=2（I1 与 SYNTH 都落在该小时）、resolved=1、false_positive=1
        //（I5 与 I7 都在本小时收尾，后者按误报列统计）
        JsonNode currentHour = bucketContaining(hourly, anchor.truncatedTo(ChronoUnit.HOURS));
        assertThat(currentHour.get("created").asLong()).as("本小时检出 I1 + SYNTH").isEqualTo(2L);
        assertThat(currentHour.get("resolved").asLong()).as("resolved 只认 status=4 那行（I7 归 false_positive 列）").isEqualTo(1L);
        assertThat(currentHour.get("false_positive").asLong()).as("只有 status=7 那行算误报").isEqualTo(1L);

        JsonNode daily = dashboard("7d", null).get("trend");
        assertThat(daily.size()).as("7d ⇒ 7 个天桶").isEqualTo(7);
        assertThat(ChronoUnit.DAYS.between(parseBucket(daily.get(0).get("bucket").asText()),
                parseBucket(daily.get(1).get("bucket").asText()))).as("相邻桶差 1 天").isEqualTo(1L);
        long createdSum = 0L;
        for (JsonNode row : daily) {
            createdSum += row.get("created").asLong();
        }
        assertThat(createdSum).as("天桶求和 = 全部 8 行").isEqualTo(8L);
    }

    @Test
    @DisplayName("⑥distWindow 只动分布段：四档各 12 桶（5min/15min/30min/1h），空桶按 0 不插值，trend 逐字不变")
    void distWindowAffectsOnlyTypeDistribution() throws Exception {
        JsonNode trendBaseline = dashboard("24h", "6h").get("trend");

        assertDistWindow("1h", ChronoUnit.MINUTES, 5);
        assertDistWindow("3h", ChronoUnit.MINUTES, 15);
        assertDistWindow("6h", ChronoUnit.MINUTES, 30);
        assertDistWindow("12h", ChronoUnit.HOURS, 1);

        assertThat(dashboard("24h", "1h").get("trend").toString())
                .as("⛔ distWindow 泄漏进 trend").isEqualTo(trendBaseline.toString());
        assertThat(dashboard("24h", "3h").get("trend").toString())
                .as("⛔ distWindow 泄漏进 trend（3h 档）").isEqualTo(trendBaseline.toString());
    }

    private void assertDistWindow(String window, ChronoUnit unit, long width) throws Exception {
        JsonNode dist = dashboard("24h", window).get("type_distribution");
        List<JsonNode> synth = new ArrayList<>();
        for (JsonNode row : dist) {
            assertThat(row.has("bucket")).as("分布段也要 bucket 字段").isTrue();
            assertThat(row.has("type")).isTrue();
            assertThat(row.has("count")).isTrue();
            if (SYNTH_TYPE.equals(row.get("type").asText())) {
                synth.add(row);
            }
        }
        assertThat(synth.size()).as(window + " ⇒ 该类型必须铺满 12 个桶（空桶按 0）").isEqualTo(12);
        long hits = 0L;
        for (JsonNode row : synth) {
            LocalDateTime bucket = parseBucket(row.get("bucket").asText());
            boolean contains = !bucket.isAfter(synthAt) && bucket.plus(width, unit).isAfter(synthAt);
            if (contains) {
                assertThat(row.get("count").asLong()).as(window + " 那唯一一条要落在包含它的桶里").isEqualTo(1L);
                hits++;
            } else {
                assertThat(row.get("count").asLong()).as(window + " 空桶必须回 0，⛔ 不许省略").isZero();
            }
        }
        assertThat(hits).as("有且只有一个桶计数为 1").isEqualTo(1L);
        // 桶宽：相邻桶的间距必须等于窗口宽度
        assertThat(unit.between(parseBucket(synth.get(0).get("bucket").asText()),
                parseBucket(synth.get(1).get("bucket").asText()))).as(window + " 的桶宽").isEqualTo(width);
    }

    @Test
    @DisplayName("⑦非法入参：结构化拒绝 + 稳定机器码（工单 ⑨ 那一族，⛔ 只回中文话术）")
    void invalidParamsRejectedWithMachineCode() throws Exception {
        mockMvc.perform(get("/ops/dashboard").param("range", "13d"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("DASHBOARD_RANGE_INVALID")));
        mockMvc.perform(get("/ops/dashboard").param("distWindow", "2h"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("DASHBOARD_DIST_WINDOW_INVALID")));
        mockMvc.perform(get("/ops/dashboard").param("distWindow", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("DASHBOARD_DIST_WINDOW_INVALID")));
    }

    @Test
    @DisplayName("⑧service_health 拿不到读数 ⇒ UNKNOWN，且 latency_ms/availability 为 null（⛔ 不许编健康值）")
    void unreachableServiceReadsUnknownWithoutInventedNumbers() throws Exception {
        JsonNode health = dashboard("24h", null).get("service_health");
        List<String> names = new ArrayList<>();
        for (JsonNode row : health) {
            names.add(row.get("service").asText());
        }
        assertThat(names).as("配置的靶必须在清单里（发现面关着也要按 UNKNOWN 报出，⛔ 静默丢弃）")
                .contains("it-unreachable-svc");
        for (JsonNode row : health) {
            if ("it-unreachable-svc".equals(row.get("service").asText())) {
                assertThat(row.get("status").asText()).as("拿不到读数 ⇒ UNKNOWN").isEqualTo("UNKNOWN");
                assertThat(row.has("latency_ms")).as("latency_ms 这一键要在（值是 null）").isTrue();
                assertThat(row.get("latency_ms").isNull()).as("⛔ 拿不到不许填 0").isTrue();
                assertThat(row.has("availability")).isTrue();
                assertThat(row.get("availability").isNull()).as("⛔ 拿不到不许编 0.999").isTrue();
                return;
            }
        }
        throw new AssertionError("service_health 里没有 it-unreachable-svc：" + health);
    }

    @Test
    @DisplayName("⑨recent：每行五键齐 + 按 detected_at 倒序")
    void recentRowsHaveFiveKeysAndAreNewestFirst() throws Exception {
        JsonNode recent = dashboard("24h", null).get("recent");
        assertThat(recent.size()).as("夹具共 8 行，未超上限 10").isEqualTo(8);
        for (JsonNode row : recent) {
            for (String key : List.of("incident_no", "title", "severity", "status", "detected_at")) {
                assertThat(row.has(key)).as("recent 缺 " + key).isTrue();
            }
        }
        assertThat(parseTime(recent.get(0).get("detected_at").asText()))
                .as("首行是最新检出").isEqualTo(synthAt);
        assertThat(parseTime(recent.get(0).get("detected_at").asText()))
                .isAfterOrEqualTo(parseTime(recent.get(1).get("detected_at").asText()));
    }

    @Test
    @DisplayName("⑩incident_metrics.open_by_severity：四键固定、缺档补 0、只数活动态且总和 == kpis.open_incidents")
    void incidentMetricsOpenBySeverityZeroFillsAndMatchesOpenCount() throws Exception {
        JsonNode base = dashboard("24h", null);
        assertThat(base.has("incident_metrics")).as("顶层必须新增 incident_metrics 段").isTrue();
        JsonNode baseCounts = base.get("incident_metrics").get("open_by_severity");
        assertThat(baseCounts.size()).as("四键恒在").isEqualTo(4);
        assertThat(baseCounts.get("1").asLong()).as("base 夹具无 severity=1 活动态 ⇒ 补 0").isZero();
        assertThat(baseCounts.get("2").asLong()).isEqualTo(5L);
        assertThat(baseCounts.get("3").asLong()).isZero();
        assertThat(baseCounts.get("4").asLong()).isZero();
        assertThat(sumSeverityCounts(baseCounts))
                .as("四档之和 == kpis.open_incidents").isEqualTo(base.get("kpis").get("open_incidents").asLong());

        seedIncident(20, 1, 1, NOISE_TYPE, anchor.minusHours(4), null);
        seedIncident(21, 2, 3, NOISE_TYPE, anchor.minusHours(4), null);
        seedIncident(22, 5, 4, NOISE_TYPE, anchor.minusHours(5), null);
        seedIncident(23, 4, 1, NOISE_TYPE, anchor.minusHours(6), anchor.minusHours(5)); // 终态不计

        JsonNode data = dashboard("24h", null);
        JsonNode counts = data.get("incident_metrics").get("open_by_severity");
        assertThat(counts.size()).isEqualTo(4);
        assertThat(counts.get("1").asLong()).as("活动态 severity=1 仅 1 行（终态那行不计）").isEqualTo(1L);
        assertThat(counts.get("2").asLong()).isEqualTo(5L);
        assertThat(counts.get("3").asLong()).isEqualTo(1L);
        assertThat(counts.get("4").asLong()).isEqualTo(1L);
        assertThat(sumSeverityCounts(counts)).as("四档之和 == kpis.open_incidents")
                .isEqualTo(data.get("kpis").get("open_incidents").asLong()).isEqualTo(8L);
    }

    @Test
    @DisplayName("⑪incident_metrics.open_yesterday：昨日同时刻未关闭口径与 delta")
    void incidentMetricsOpenYesterdayUsesYesterdaySameTime() throws Exception {
        // base 8 行检出时间都落在最近 4 小时内 ⇒ 昨日同时刻均未检出，不参与
        seedIncident(24, 1, 2, NOISE_TYPE, anchor.minusDays(2), null);
        seedIncident(25, 4, 2, NOISE_TYPE, anchor.minusDays(2), anchor.minusHours(12));
        seedIncident(26, 1, 2, NOISE_TYPE, anchor.minusHours(1), null);

        JsonNode data = dashboard("24h", null);
        JsonNode metrics = data.get("incident_metrics");
        assertThat(metrics.get("open_yesterday").asLong())
                .as("昨日之前检出且当时未关闭 2 条（含之后才解决的 1 条；不含今天新检出）").isEqualTo(2L);
        long openNow = data.get("kpis").get("open_incidents").asLong();
        assertThat(metrics.get("open_delta_yesterday").asLong())
                .as("delta = kpis.open_incidents - open_yesterday").isEqualTo(openNow - 2L).isEqualTo(5L);
    }

    @Test
    @DisplayName("⑫incident_metrics.avg_handle_minutes_prev/delta：上一等长窗口与当前窗口分别手算，24h/7d 不同")
    void incidentMetricsHandleAveragePrevAndDeltaFollowRangeWindow() throws Exception {
        // A：24h 的上一窗口 [-48h,-24h) 样本，时长 240 分钟；同时落在 7d 的当前窗口
        seedIncident(30, 4, 2, NOISE_TYPE, anchor.minusHours(30), anchor.minusHours(26));
        // B：只在 7d 的上一窗口 [-336h,-168h) 样本，时长 300 分钟
        seedIncident(31, 4, 2, NOISE_TYPE, anchor.minusDays(9).minusMinutes(300), anchor.minusDays(9));

        JsonNode d24 = dashboard("24h", null);
        JsonNode d7 = dashboard("7d", null);

        assertThat(d24.get("kpis").get("avg_handle_minutes").asDouble())
                .as("24h 当前窗口仅 base 两行：avg(180,120)=150").isCloseTo(150.0,
                        org.assertj.core.data.Offset.offset(0.01));
        assertThat(d24.get("incident_metrics").get("avg_handle_minutes_prev").asDouble())
                .as("24h 上一窗口仅 A：240").isCloseTo(240.0, org.assertj.core.data.Offset.offset(0.01));
        assertThat(d24.get("incident_metrics").get("avg_handle_minutes_delta").asDouble())
                .as("150 - 240 = -90").isCloseTo(-90.0, org.assertj.core.data.Offset.offset(0.01));

        assertThat(d7.get("kpis").get("avg_handle_minutes").asDouble())
                .as("7d 当前窗口含 base 两行 + A：avg(180,120,240)=180").isCloseTo(180.0,
                        org.assertj.core.data.Offset.offset(0.01));
        assertThat(d7.get("incident_metrics").get("avg_handle_minutes_prev").asDouble())
                .as("7d 上一窗口仅 B：300").isCloseTo(300.0, org.assertj.core.data.Offset.offset(0.01));
        assertThat(d7.get("incident_metrics").get("avg_handle_minutes_delta").asDouble())
                .as("180 - 300 = -120").isCloseTo(-120.0, org.assertj.core.data.Offset.offset(0.01));
    }

    @Test
    @DisplayName("⑬incident_metrics.avg_handle_minutes_prev/delta：无上一窗口样本或当前为 null ⇒ null")
    void incidentMetricsHandleAverageNullPropagation() throws Exception {
        JsonNode base = dashboard("24h", null);
        assertThat(base.get("incident_metrics").get("avg_handle_minutes_prev").isNull())
                .as("base 无上一窗口样本 ⇒ null").isTrue();
        assertThat(base.get("incident_metrics").get("avg_handle_minutes_delta").isNull())
                .as("prev 为 null ⇒ delta null").isTrue();

        update("UPDATE ops_incident SET resolved_at = NULL WHERE id BETWEEN "
                + INCIDENT_BASE + " AND " + (INCIDENT_BASE + 99));
        seedIncident(32, 4, 2, NOISE_TYPE, anchor.minusHours(30), anchor.minusHours(26));
        JsonNode noCurrent = dashboard("24h", null);
        assertThat(noCurrent.get("kpis").has("avg_handle_minutes")).isTrue();
        assertThat(noCurrent.get("kpis").get("avg_handle_minutes").isNull())
                .as("当前窗口无已解决样本 ⇒ kpis 均值为 null").isTrue();
        assertThat(noCurrent.get("incident_metrics").get("avg_handle_minutes_prev").asDouble())
                .as("上一窗口仍有样本").isCloseTo(240.0, org.assertj.core.data.Offset.offset(0.01));
        assertThat(noCurrent.get("incident_metrics").get("avg_handle_minutes_delta").isNull())
                .as("当前为 null ⇒ delta 也 null").isTrue();
    }

    @Test
    @DisplayName("⑭incident_metrics.avg_handle_trend：固定 7 天、空日 null、有样本日手算、range 不影响")
    void incidentMetricsHandleTrendIsFixedSevenDays() throws Exception {
        seedIncident(33, 4, 2, NOISE_TYPE, anchor.minusDays(1).minusMinutes(90), anchor.minusDays(1));

        JsonNode d24 = dashboard("24h", null).get("incident_metrics").get("avg_handle_trend");
        JsonNode d7 = dashboard("7d", null).get("incident_metrics").get("avg_handle_trend");

        assertThat(d24.size()).as("固定 7 个自然日").isEqualTo(7);
        LocalDate today = anchor.toLocalDate();
        for (int i = 0; i < 7; i++) {
            JsonNode row = d24.get(i);
            assertThat(parseBucket(row.get("bucket").asText()))
                    .as("桶按日期升序，从 today-6 到 today 00:00")
                    .isEqualTo(today.minusDays(6 - i).atStartOfDay());
            if (i == 5) {
                assertThat(row.get("avg_handle_minutes").asDouble()).as("昨日样本 90 分钟")
                        .isCloseTo(90.0, org.assertj.core.data.Offset.offset(0.01));
            } else if (i == 6) {
                assertThat(row.get("avg_handle_minutes").asDouble()).as("今日 base 两行 avg(180,120)=150")
                        .isCloseTo(150.0, org.assertj.core.data.Offset.offset(0.01));
            } else {
                assertThat(row.has("avg_handle_minutes")).isTrue();
                assertThat(row.get("avg_handle_minutes").isNull()).as("空日必须是 null（⛔ 补 0）").isTrue();
            }
        }
        assertThat(d7.toString()).as("range 改变不影响固定 7 天趋势").isEqualTo(d24.toString());
    }

    @Test
    @DisplayName("⑮incident_metrics 周口径：周一边界、resolved 子集、上周事件与 rate")
    void incidentMetricsWeeklyMetricsUseMondayBoundaries() throws Exception {
        update("DELETE FROM ops_incident WHERE id BETWEEN " + INCIDENT_BASE + " AND " + (INCIDENT_BASE + 99));
        LocalDateTime weekStart = anchor.toLocalDate().with(DayOfWeek.MONDAY).atStartOfDay();
        LocalDateTime lastWeekStart = weekStart.minusWeeks(1);
        seedIncident(40, 1, 2, NOISE_TYPE, weekStart, null);
        seedIncident(41, 4, 2, NOISE_TYPE, weekStart, weekStart);
        seedIncident(42, 1, 2, NOISE_TYPE, lastWeekStart, null);
        seedIncident(43, 1, 2, NOISE_TYPE, lastWeekStart.minusDays(1), null); // 更早，两周前不计

        JsonNode metrics = dashboard("24h", null).get("incident_metrics");
        assertThat(metrics.get("week_events").asLong()).isEqualTo(2L);
        assertThat(metrics.get("week_resolved").asLong()).as("分母子集：本周 2 条中 1 条 resolved_at 非空").isEqualTo(1L);
        assertThat(metrics.get("last_week_events").asLong()).as("上周一 00:00 起仅 1 条").isEqualTo(1L);
        assertThat(metrics.get("week_delta_events").asLong()).isEqualTo(1L);
        assertThat(metrics.get("week_resolved_rate").asDouble()).isCloseTo(0.5,
                org.assertj.core.data.Offset.offset(1e-6));
    }

    @Test
    @DisplayName("⑯incident_metrics 周口径：本周 0 事件时 week_resolved_rate 为 null（⛔ 写 0）")
    void incidentMetricsWeekRateIsNullWhenNoEvents() throws Exception {
        update("DELETE FROM ops_incident WHERE id BETWEEN " + INCIDENT_BASE + " AND " + (INCIDENT_BASE + 99));

        JsonNode metrics = dashboard("24h", null).get("incident_metrics");
        assertThat(metrics.get("week_events").asLong()).isZero();
        assertThat(metrics.get("week_resolved").asLong()).isZero();
        assertThat(metrics.get("last_week_events").asLong()).isZero();
        assertThat(metrics.get("week_delta_events").asLong()).isZero();
        assertThat(metrics.has("week_resolved_rate")).isTrue();
        assertThat(metrics.get("week_resolved_rate").isNull()).as("分母 0 ⇒ null").isTrue();
    }

    @Test
    @DisplayName("⑰severity_distribution：固定 4×12=48 行、升序与空桶 0、与 type_distribution 同骨架、3h 桶宽 15min、range 不影响")
    void severityDistributionHasFixedFourByTwelveSkeleton() throws Exception {
        // base 夹具已有 severity=2 的事件；补一条 severity=1 落在 synthAt 所在桶；severity 3/4 保持无数据
        seedIncident(27, 1, 1, NOISE_TYPE, synthAt, null);

        JsonNode data = dashboard("24h", "3h");
        JsonNode rows = data.get("severity_distribution");
        assertThat(rows.size()).as("固定 4 档 × 12 桶 = 48 行").isEqualTo(48);

        List<String> severity1Buckets = new ArrayList<>();
        int index = 0;
        for (int severity = 1; severity <= 4; severity++) {
            for (int i = 0; i < 12; i++) {
                JsonNode row = rows.get(index++);
                assertThat(row.has("bucket")).isTrue();
                assertThat(row.has("severity")).isTrue();
                assertThat(row.has("count")).isTrue();
                assertThat(row.get("severity").asInt()).as("按 severity 升序").isEqualTo(severity);
                LocalDateTime bucketAt = parseBucket(row.get("bucket").asText());
                if (i > 0) {
                    assertThat(ChronoUnit.MINUTES.between(
                            parseBucket(rows.get(index - 2).get("bucket").asText()), bucketAt))
                            .as("3h 档桶宽 15 分钟").isEqualTo(15L);
                }
                if (severity == 1) {
                    severity1Buckets.add(row.get("bucket").asText());
                    boolean contains = !bucketAt.isAfter(synthAt) && bucketAt.plusMinutes(15).isAfter(synthAt);
                    if (contains) {
                        assertThat(row.get("count").asLong()).as("severity=1 命中桶计数为 1").isEqualTo(1L);
                    } else {
                        assertThat(row.get("count").asLong()).as("severity=1 空桶按 0").isZero();
                    }
                } else if (severity == 3 || severity == 4) {
                    assertThat(row.get("count").asLong()).as("无数据档位空桶按 0").isZero();
                }
            }
        }

        long severity2Total = 0L;
        long severity2NonZeroBuckets = 0L;
        for (JsonNode row : rows) {
            if (row.get("severity").asInt() == 2) {
                long count = row.get("count").asLong();
                severity2Total += count;
                if (count > 0) {
                    severity2NonZeroBuckets++;
                }
            }
        }
        assertThat(severity2Total).as("severity=2 有数据").isGreaterThan(0L);
        assertThat(severity2NonZeroBuckets).as("12 桶未铺满 ⇒ 存在空桶（按 0 不走 null）").isBetween(1L, 11L);

        List<String> typeBuckets = new ArrayList<>();
        JsonNode typeDist = data.get("type_distribution");
        String firstType = typeDist.get(0).get("type").asText();
        for (JsonNode row : typeDist) {
            if (firstType.equals(row.get("type").asText())) {
                typeBuckets.add(row.get("bucket").asText());
            }
        }
        assertThat(severity1Buckets).as("与 type_distribution 同一窗口/桶骨架").isEqualTo(typeBuckets);

        JsonNode d7 = dashboard("7d", "3h");
        assertThat(d7.get("severity_distribution").toString())
                .as("range 改变不影响固定 distWindow 的严重度分布").isEqualTo(rows.toString());

        JsonNode d1 = dashboard("24h", "1h").get("severity_distribution");
        assertThat(d1.size()).as("1h 档同样固定 48 行").isEqualTo(48);
        assertThat(ChronoUnit.MINUTES.between(parseBucket(d1.get(0).get("bucket").asText()),
                parseBucket(d1.get(1).get("bucket").asText()))).as("1h 档桶宽 5 分钟").isEqualTo(5L);
        assertThat(d1.toString()).as("distWindow 改变会改变严重度分布").isNotEqualTo(rows.toString());
    }

    // ---------------- 工装 ----------------

    private static long sumSeverityCounts(JsonNode counts) {
        return counts.get("1").asLong() + counts.get("2").asLong()
                + counts.get("3").asLong() + counts.get("4").asLong();
    }

    private JsonNode dashboard(String range, String distWindow) throws Exception {
        var builder = get("/ops/dashboard");
        if (range != null) {
            builder = builder.param("range", range);
        }
        if (distWindow != null) {
            builder = builder.param("distWindow", distWindow);
        }
        String body = mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
        return JSON.readTree(body).get("data");
    }

    private static LocalDateTime parseBucket(String iso) {
        return LocalDateTime.parse(iso, ISO_SEC);
    }

    private static LocalDateTime parseTime(String iso) {
        String s = iso.replace(' ', 'T');
        if (s.length() == 16) {
            s = s + ":00"; // LocalDateTime.toString() 在秒为 0 时会省掉秒，夹具不靠这个
        }
        return LocalDateTime.parse(s.substring(0, 19), ISO_SEC);
    }

    private static JsonNode bucketContaining(JsonNode buckets, LocalDateTime at) {
        for (JsonNode row : buckets) {
            LocalDateTime start = parseBucket(row.get("bucket").asText());
            if (!start.isAfter(at) && start.plusHours(1).isAfter(at)) {
                return row;
            }
        }
        throw new AssertionError("没有任何桶包含 " + at + " ⇒ 窗口锚点或桶铺法错了：" + buckets);
    }

    private static LocalDateTime dbNow() {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT NOW()")) {
            rs.next();
            return rs.getTimestamp(1).toLocalDateTime();
        } catch (Exception e) {
            throw new IllegalStateException("读 DB 时钟失败: " + e.getMessage(), e);
        }
    }

    private static void update(String... sqls) {
        ItSql.update(sqls);
    }

    private static long scalar(String sql) {
        return ItSql.scalarLongOrMinusOne(sql);
    }
}
