package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * MallOps 运维总览口（04 §A1，工单 ②-1）：一次回六段 —— kpis / trend / type_distribution /
 * service_health / repair_outcomes / recent。<b>只读</b>，⛔ 本类无任何 INSERT/UPDATE。
 *
 * <p>ops_* 表无 MBG 映射 ⇒ 照其余四个 ops 控制器的形制走裸 JDBC（值一律走占位符；WHERE 片段与
 * {@code DATE_FORMAT} 模板是静态常量，⛔ 不拼用户输入）。
 *
 * <p>🔴 时钟口径（本口最容易假绿的一处）：窗口锚点取<b>数据库 NOW()</b>，⛔ 不用宿主时钟 ——
 * DB 时区与 JVM 相差数小时时（容器档就是 UTC），拿 {@code LocalDateTime.now()} 当锚点会让
 * 「窗口内」这条口径静默错位。桶骨架由该锚点算出，行归属用 SQL 侧截断，两者边界一致
 * ⇒ 命中窗口的每一行必然落进已铺出的某个桶。
 *
 * <p>🔴 不编数：{@code service_health} 拿不到读数 ⇒ {@code status=UNKNOWN} 且
 * {@code latency_ms}/{@code availability} 为 null（可用性现库无台账 ⇒ 恒 null）；
 * 成功率分母为 0 ⇒ null；聚合查询本身失败 ⇒ 整个口回 {@code DASHBOARD_AGGREGATION_FAILED}，
 * ⛔ 回一个全 0 空壳（工单 ②「⛔ 把读不到念成 0」）。
 */
@Controller
@Hidden
@Tag(name = "OpsDashboardController", description = "MallOps 运维总览只读接口")
@RequestMapping("/ops/dashboard")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsDashboardController {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpsDashboardController.class);

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter ISO_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final DateTimeFormatter SQL_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** range ⇒ 窗口小时数（04 §A1 v1.3：只有这两档） */
    private static final Map<String, Integer> RANGE_HOURS = Map.of("24h", 24, "7d", 24 * 7);
    /** distWindow ⇒ (窗口跨度分钟, 桶宽分钟)。⑦ 拍板把三档都定成 12 桶：60/5、360/30、720/60。 */
    private static final Map<String, DistWindow> DIST_WINDOWS = Map.of(
            "1h", new DistWindow(60, 5),
            "6h", new DistWindow(360, 30),
            "12h", new DistWindow(720, 60));

    private static final String HOUR_FORMAT = "%Y-%m-%d %H:00:00";
    private static final String DAY_FORMAT = "%Y-%m-%d 00:00:00";
    private static final String MINUTE_FORMAT = "%Y-%m-%d %H:%i:00";
    /** 活动态集合（03 §4.2 v1.12：ESCALATED(5) 计入活动集；终态 4/6/7 不占坑） */
    private static final String ACTIVE_INCIDENT_STATUSES = "1,2,3,5";
    private static final int RECENT_LIMIT = 10;
    private static final int HEALTH_TIMEOUT_MS = 2000;
    private static final long HEALTH_CACHE_MS = 30_000L;

    private static final IErrorCode RANGE_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "DASHBOARD_RANGE_INVALID: range 只能是 24h 或 7d";
        }
    };

    private static final IErrorCode DIST_WINDOW_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "DASHBOARD_DIST_WINDOW_INVALID: distWindow 只能是 1h、6h 或 12h";
        }
    };

    @Autowired
    private DataSource dataSource;

    /** 发现面可缺（IT 档关掉 Nacos；⛔ 本口不硬依赖它）：缺了就只能按配置的靶报 UNKNOWN */
    @Autowired(required = false)
    private DiscoveryClient discoveryClient;

    /** 发现面之外的补充靶（逗号分隔服务名，默认空）；⛔ 不在代码里点名端口 */
    @Value("${mall.ops.dashboard.services:}")
    private String extraHealthTargets;

    private final HttpClient healthClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(HEALTH_TIMEOUT_MS))
            .build();

    private volatile List<Map<String, Object>> healthCache;
    private volatile long healthCacheAt;

    /** 04 §A1 六段总览。入参非法 ⇒ 结构化拒绝 + 稳定机器码（工单 ⑨ 那一族）。 */
    @Operation(summary = "运维总览（KPI/趋势/类型分布/服务健康/修复结果/最近事件）")
    @RequestMapping(value = "", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> dashboard(
            @RequestParam(value = "range", required = false, defaultValue = "24h") String range,
            @RequestParam(value = "distWindow", required = false, defaultValue = "6h") String distWindow) {

        Integer rangeHours = RANGE_HOURS.get(range);
        if (rangeHours == null) {
            return CommonResult.failed(RANGE_INVALID);
        }
        DistWindow dist = DIST_WINDOWS.get(distWindow);
        if (dist == null) {
            return CommonResult.failed(DIST_WINDOW_INVALID);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        try (Connection conn = dataSource.getConnection()) {
            LocalDateTime now = dbNow(conn);
            LocalDateTime windowStart = now.minusHours(rangeHours);
            long[] repair = repairAggregates(conn, windowStart, now);
            long denominator = repair[0] + repair[1];
            Double successRate = denominator == 0 ? null : (double) repair[0] / denominator;

            data.put("kpis", kpis(conn, now, windowStart, successRate));
            data.put("trend", trend(conn, now, rangeHours));
            data.put("type_distribution", typeDistribution(conn, now, dist));
            data.put("service_health", serviceHealth());
            data.put("repair_outcomes", repairOutcomes(repair));
            data.put("recent", recent(conn));
        } catch (Exception e) {
            LOGGER.error("DASHBOARD_AGGREGATION_FAILED（详见服务端日志）", e);
            return CommonResult.failed("DASHBOARD_AGGREGATION_FAILED");
        }
        return CommonResult.success(data);
    }

    // ---------------- 六段 ----------------

    /** 段 1：活动态事件数（当下水面，无窗口）/ 当日新建 / 窗口内成功率 / 窗口内平均处理时长 */
    private Map<String, Object> kpis(Connection conn, LocalDateTime now, LocalDateTime windowStart,
                                     Double successRate) throws Exception {
        LocalDateTime dayStart = now.toLocalDate().atStartOfDay();
        Map<String, Object> kpis = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT"
                + " COALESCE(SUM(status IN (" + ACTIVE_INCIDENT_STATUSES + ")), 0),"
                + " COALESCE(SUM(detected_at >= ? AND detected_at < ?), 0),"
                + " AVG(CASE WHEN resolved_at IS NOT NULL AND resolved_at >= ? AND resolved_at <= ?"
                + "     THEN TIMESTAMPDIFF(MINUTE, detected_at, resolved_at) END)"
                + " FROM ops_incident")) {
            ps.setTimestamp(1, Timestamp.valueOf(dayStart));
            ps.setTimestamp(2, Timestamp.valueOf(dayStart.plusDays(1)));
            ps.setTimestamp(3, Timestamp.valueOf(windowStart));
            ps.setTimestamp(4, Timestamp.valueOf(now));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                kpis.put("open_incidents", rs.getLong(1));
                kpis.put("opened_today", rs.getLong(2));
                kpis.put("repair_success_rate", successRate);
                double avgHandle = rs.getDouble(3);
                kpis.put("avg_handle_minutes", rs.wasNull() ? null : Math.round(avgHandle * 100) / 100.0);
            }
        }
        return kpis;
    }

    /** 段 2：trend —— 桶粒度随 range（24h⇒小时、7d⇒天），字段名 bucket（v1.3 由 date 改） */
    private List<Map<String, Object>> trend(Connection conn, LocalDateTime now, int rangeHours) throws Exception {
        boolean hourly = rangeHours <= 24;
        ChronoUnit unit = hourly ? ChronoUnit.HOURS : ChronoUnit.DAYS;
        int buckets = hourly ? 24 : 7;
        LocalDateTime first = (hourly ? now.truncatedTo(ChronoUnit.HOURS) : now.toLocalDate().atStartOfDay())
                .minus(buckets - 1L, unit);
        LocalDateTime end = first.plus(buckets, unit);
        String format = hourly ? HOUR_FORMAT : DAY_FORMAT;

        Map<String, long[]> byBucket = new LinkedHashMap<>();
        for (int i = 0; i < buckets; i++) {
            byBucket.put(SQL_SEC.format(first.plus(i, unit)), new long[3]);
        }
        readGrouped(conn, "SELECT DATE_FORMAT(detected_at, ?), COUNT(*) FROM ops_incident"
                        + " WHERE detected_at >= ? AND detected_at < ? GROUP BY 1",
                format, first, end, rs -> byBucket.computeIfAbsent(rs.getString(1), k -> new long[3])[0]
                        += rs.getLong(2));
        readGrouped(conn, "SELECT DATE_FORMAT(resolved_at, ?), COALESCE(SUM(status = 4), 0),"
                        + " COALESCE(SUM(status = 7), 0) FROM ops_incident"
                        + " WHERE resolved_at IS NOT NULL AND resolved_at >= ? AND resolved_at < ? GROUP BY 1",
                format, first, end, rs -> {
                    long[] cell = byBucket.computeIfAbsent(rs.getString(1), k -> new long[3]);
                    cell[1] += rs.getLong(2);
                    cell[2] += rs.getLong(3);
                });

        List<Map<String, Object>> trend = new ArrayList<>(buckets);
        for (Map.Entry<String, long[]> entry : byBucket.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("bucket", iso(entry.getKey()));
            row.put("created", entry.getValue()[0]);
            row.put("resolved", entry.getValue()[1]);
            row.put("false_positive", entry.getValue()[2]);
            trend.add(row);
        }
        return trend;
    }

    /**
     * 段 3：type_distribution —— <b>只</b>受 distWindow 影响。窗口内出现过的每个类型都铺满整段桶，
     * ⛔ 空桶省略（分布图少一格就把「没有」画成「不知道」），⛔ 不插值。
     */
    private List<Map<String, Object>> typeDistribution(Connection conn, LocalDateTime now, DistWindow dist)
            throws Exception {
        int buckets = dist.spanMinutes() / dist.stepMinutes();
        LocalDateTime lastStart = truncate(now, dist);
        LocalDateTime first = lastStart.minus((long) (buckets - 1) * dist.stepMinutes(), ChronoUnit.MINUTES);
        LocalDateTime end = lastStart.plusMinutes(dist.stepMinutes());

        Map<String, Map<String, Long>> perType = new TreeMap<>();
        readGrouped(conn, "SELECT " + dist.expression() + ", type, COUNT(*) FROM ops_incident"
                        + " WHERE detected_at >= ? AND detected_at < ? GROUP BY 1, 2",
                null, first, end, rs -> perType
                        .computeIfAbsent(rs.getString(2), k -> new LinkedHashMap<>())
                        .merge(rs.getString(1), rs.getLong(3), Long::sum));

        List<Map<String, Object>> distribution = new ArrayList<>();
        for (Map.Entry<String, Map<String, Long>> entry : perType.entrySet()) {
            for (int i = 0; i < buckets; i++) {
                String bucket = SQL_SEC.format(first.plusMinutes((long) i * dist.stepMinutes()));
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("bucket", iso(bucket));
                row.put("type", entry.getKey());
                row.put("count", entry.getValue().getOrDefault(bucket, 0L));
                distribution.add(row);
            }
        }
        return distribution;
    }

    /**
     * 段 4：service_health —— 聚合各服务 {@code /actuator/health}（04 §A1 v1.3；06 §5.1 的「待定聚合口」收敛于此）。
     * 靶清单 = 发现面上的服务名（⛔ 本仓不点名端口）+ {@code mall.ops.dashboard.services} 补充；
     * 探活超时 2s、整段缓存 30s。
     */
    private List<Map<String, Object>> serviceHealth() {
        List<Map<String, Object>> cached = healthCache;
        if (cached != null && System.currentTimeMillis() - healthCacheAt < HEALTH_CACHE_MS) {
            return cached;
        }
        synchronized (this) {
            cached = healthCache;
            if (cached != null && System.currentTimeMillis() - healthCacheAt < HEALTH_CACHE_MS) {
                return cached;
            }
            List<Map<String, Object>> fresh = buildServiceHealth();
            healthCache = fresh;
            healthCacheAt = System.currentTimeMillis();
            return fresh;
        }
    }

    private List<Map<String, Object>> buildServiceHealth() {
        TreeSet<String> targets = new TreeSet<>();
        if (discoveryClient != null) {
            try {
                targets.addAll(discoveryClient.getServices());
            } catch (Exception ignore) {
                // 发现面本身不可用：下面每枚靶都会读成 UNKNOWN，⛔ 在这里编一份「全健康」清单
            }
        }
        for (String extra : extraHealthTargets.split(",")) {
            if (!extra.isBlank()) {
                targets.add(extra.trim());
            }
        }
        List<Map<String, Object>> health = new ArrayList<>();
        for (String service : targets) {
            health.add(probe(service));
        }
        return health;
    }

    private Map<String, Object> probe(String service) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("service", service);
        row.put("status", "UNKNOWN");
        row.put("latency_ms", null);
        row.put("availability", null); // 现库没有可用性台账 ⇒ 恒 null，⛔ 编一个 0.999

        ServiceInstance instance = firstInstance(service);
        if (instance == null) {
            return row;
        }
        long beganAt = System.nanoTime();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(instance.getUri() + "/actuator/health"))
                    .timeout(Duration.ofMillis(HEALTH_TIMEOUT_MS))
                    .GET()
                    .build();
            HttpResponse<String> response = healthClient.send(request, HttpResponse.BodyHandlers.ofString());
            long elapsedMs = (System.nanoTime() - beganAt) / 1_000_000L;
            if (response.statusCode() != 200) {
                return row; // 拿不到可解析的读数 ⇒ 维持 UNKNOWN，⛔ 按状态码反推 DOWN
            }
            String status = JSON.readTree(response.body()).path("status").asText("");
            String mapped = switch (status) {
                case "UP" -> "HEALTHY";
                case "DOWN" -> "DOWN";
                case "DEGRADED", "OUT_OF_SERVICE" -> "DEGRADED";
                default -> "UNKNOWN";
            };
            row.put("status", mapped);
            if (!"UNKNOWN".equals(mapped)) {
                row.put("latency_ms", elapsedMs); // 这一次量到的真实往返；⛔ 没量到就不填
            }
            return row;
        } catch (Exception e) {
            return row; // 超时/连不上 ⇒ UNKNOWN（04 §A1「单服务拿不到读数 ⇒ UNKNOWN」）
        }
    }

    private ServiceInstance firstInstance(String service) {
        if (discoveryClient == null) {
            return null;
        }
        try {
            List<ServiceInstance> instances = discoveryClient.getInstances(service);
            return instances == null || instances.isEmpty() ? null : instances.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    /** 段 5：repair_outcomes —— 结果码分列（v1.6；🔴 2026-10-21 改口径：验证通过即成功） */
    private Map<String, Object> repairOutcomes(long[] repair) {
        Map<String, Object> outcomes = new LinkedHashMap<>();
        outcomes.put("verified", repair[0]);
        outcomes.put("failed", repair[1]);
        outcomes.put("already_paid_other", repair[2]);
        outcomes.put("not_effective", repair[3]);
        outcomes.put("inconclusive", repair[4]);
        outcomes.put("total_terminal", repair[5]);
        return outcomes;
    }

    /**
     * 修复结果的六道计数，全部只在窗口内取（{@code finished_at} = 进终态那一刻）。
     * 终结量 = status ∈ {4 VERIFIED, 5 FAILED, 6 ESCALATED}；1/2/3（EXECUTING/VERIFYING/RECOVERING）
     * 与 202 受理态 ⛔ 计入分子或分母。
     */
    private long[] repairAggregates(Connection conn, LocalDateTime windowStart, LocalDateTime now)
            throws Exception {
        long[] values = new long[6];
        try (PreparedStatement ps = conn.prepareStatement("SELECT"
                // 🔴 2026-10-21 用户改口径（推翻 R3 的同名决定）：**修好就算成功** —— 成功分子 = `status=4 VERIFIED`
                //    （含 `outcome_code='ALREADY_PAID_OTHER'` 那一支：他方先把它修好了，业务目标同样达成）。
                //    `already_paid_other` 仍单列，但它是 verified 的**子集**（两列重叠，⛔ 再把四列相加）。
                //    未生效/不可确认仍不进分子（它们连 VERIFIED 都没到）。
                + " COALESCE(SUM(status = 4), 0),"
                + " COALESCE(SUM(status = 5), 0),"
                + " COALESCE(SUM(outcome_code = 'ALREADY_PAID_OTHER'), 0),"
                + " COALESCE(SUM(outcome_code = 'NOT_EFFECTIVE'), 0),"
                + " COALESCE(SUM(outcome_code = 'INCONCLUSIVE'), 0),"
                + " COALESCE(SUM(status IN (4,5,6)), 0)"
                + " FROM ops_repair_execution WHERE finished_at >= ? AND finished_at <= ?")) {
            ps.setTimestamp(1, Timestamp.valueOf(windowStart));
            ps.setTimestamp(2, Timestamp.valueOf(now));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                for (int i = 0; i < values.length; i++) {
                    values[i] = rs.getLong(i + 1);
                }
            }
        }
        return values;
    }

    /** 段 6：recent —— 最新十条事件（detected_at 倒序，同刻按 id 倒序保证稳定） */
    private List<Map<String, Object>> recent(Connection conn) throws Exception {
        String sql = "SELECT incident_no, title, severity, status, detected_at FROM ops_incident"
                + " ORDER BY detected_at DESC, id DESC LIMIT " + RECENT_LIMIT;
        List<Map<String, Object>> recent = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("incident_no", rs.getString(1));
                row.put("title", rs.getString(2));
                row.put("severity", rs.getObject(3));
                row.put("status", rs.getObject(4));
                row.put("detected_at", iso(rs.getObject(5, LocalDateTime.class)));
                recent.add(row);
            }
        }
        return recent;
    }

    // ---------------- 工装 ----------------

    private record DistWindow(int spanMinutes, int stepMinutes) {

        /** 桶截断表达式：只可能是这三种静态串，⛔ 用户输入进不了 SQL */
        String expression() {
            if (stepMinutes % 60 == 0) {
                return "DATE_FORMAT(detected_at, '" + HOUR_FORMAT + "')";
            }
            return "DATE_FORMAT(detected_at - INTERVAL (MINUTE(detected_at) % " + stepMinutes + ") MINUTE, '"
                    + MINUTE_FORMAT + "')";
        }
    }

    /** Java 侧算桶起点，必须和 {@link DistWindow#expression()} 的截断口径逐字一致 */
    private static LocalDateTime truncate(LocalDateTime at, DistWindow dist) {
        LocalDateTime base = at.truncatedTo(ChronoUnit.MINUTES);
        if (dist.stepMinutes() % 60 == 0) {
            return base.withMinute(0);
        }
        return base.withMinute(base.getMinute() - (base.getMinute() % dist.stepMinutes()));
    }

    private interface RowHandler {
        void handle(ResultSet rs) throws Exception;
    }

    /** 分组读数：{@code format} 非空时它是第一个占位符；边界一律走占位符 */
    private static void readGrouped(Connection conn, String sql, String format, LocalDateTime from,
                                    LocalDateTime to, RowHandler handler) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int index = 1;
            if (format != null) {
                ps.setString(index++, format);
            }
            ps.setTimestamp(index++, Timestamp.valueOf(from));
            ps.setTimestamp(index, Timestamp.valueOf(to));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    handler.handle(rs);
                }
            }
        }
    }

    private static LocalDateTime dbNow(Connection conn) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("SELECT NOW()"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getObject(1, LocalDateTime.class);
        }
    }

    /** DB 侧 "yyyy-MM-dd HH:mm:ss" 串 ⇒ ISO8601（§A1 例子里桶就是这个形状） */
    private static String iso(String dbText) {
        return dbText == null || dbText.isBlank() ? null : dbText.replace(' ', 'T');
    }

    private static String iso(LocalDateTime value) {
        return value == null ? null : ISO_SEC.format(value);
    }
}
