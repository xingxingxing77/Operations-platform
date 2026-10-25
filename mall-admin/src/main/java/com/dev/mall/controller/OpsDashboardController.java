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
 * MallOps 运维总览接口：一次返回六段数据 —— kpis / trend / type_distribution / service_health /
 * repair_outcomes / recent。只读，没有任何写库语句；ops_* 表没有 MyBatis 映射，因此直接使用 JDBC，
 * 参数一律走占位符，WHERE 片段与 DATE_FORMAT 模板都是静态常量，不拼接用户输入。
 *
 * <p>窗口锚点取数据库的 NOW()，不使用宿主时钟：数据库时区与 JVM 时区相差数小时时（容器通常跑在 UTC），
 * 用 LocalDateTime.now() 当锚点会让“窗口内”的判断静默错位。桶骨架由该锚点算出，行归属也在 SQL 侧截断，
 * 两者边界一致，命中窗口的每一行必然落进已铺出的某个桶。
 *
 * <p>读不到就报读不到：service_health 拿不到读数时 status=UNKNOWN、latency_ms 与 availability 为 null
 * （可用性没有数据来源，恒为 null）；成功率分母为 0 时为 null；聚合查询失败时整个接口返回
 * DASHBOARD_AGGREGATION_FAILED，不返回全 0 的空结果。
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

    /** range 参数对应的窗口小时数，只支持 24h 与 7d 两档。 */
    private static final Map<String, Integer> RANGE_HOURS = Map.of("24h", 24, "7d", 24 * 7);
    /** distWindow 参数 ⇒（窗口跨度分钟, 桶宽分钟）。三档都切 12 个桶：60/5、360/30、720/60。 */
    private static final Map<String, DistWindow> DIST_WINDOWS = Map.of(
            "1h", new DistWindow(60, 5),
            "6h", new DistWindow(360, 30),
            "12h", new DistWindow(720, 60));

    private static final String HOUR_FORMAT = "%Y-%m-%d %H:00:00";
    private static final String DAY_FORMAT = "%Y-%m-%d 00:00:00";
    private static final String MINUTE_FORMAT = "%Y-%m-%d %H:%i:00";
    /** 活动态事件的状态集合：1、2、3 与升级态 5；终态 4、6、7 不计入。 */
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

    /** 服务发现客户端，可以缺失（测试环境会关掉 Nacos）；缺失时目标服务只能报 UNKNOWN。 */
    @Autowired(required = false)
    private DiscoveryClient discoveryClient;

    /** 服务发现之外的补充探活目标，逗号分隔的服务名，默认为空；端口来自服务实例信息，不在代码里写死。 */
    @Value("${mall.ops.dashboard.services:}")
    private String extraHealthTargets;

    private final HttpClient healthClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(HEALTH_TIMEOUT_MS))
            .build();

    /** 最近一次服务健康结果及其构建时间，用于 30 秒缓存。 */
    private volatile List<Map<String, Object>> healthCache;
    private volatile long healthCacheAt;

    /** 六段总览。参数非法时返回带固定错误码的结构化错误。 */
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
            // L4b：运行指标 / 数据源健康 / 评测摘要（旧六段字段语义不变）
            data.put("diagnosis_runtime", diagnosisRuntime(conn, windowStart, now));
            data.put("pipeline_health", pipelineHealth(conn, now));
            data.put("evaluation_summary", evaluationSummary());
        } catch (Exception e) {
            LOGGER.error("DASHBOARD_AGGREGATION_FAILED（详见服务端日志）", e);
            return CommonResult.failed("DASHBOARD_AGGREGATION_FAILED");
        }
        return CommonResult.success(data);
    }

    // ---------------- 六段 ----------------

    /** 段 1：活动态事件数（当前值，不受窗口限制）、当日新建数、窗口内修复成功率、窗口内平均处理时长。 */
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

    /** 段 2：事件趋势。桶粒度随 range 变化（24h 按小时、7d 按天），字段名为 bucket。 */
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
     * 段 3：事件类型分布，只受 distWindow 影响。窗口内出现过的每个类型都会铺满整段桶，
     * 空桶照常输出（少画一格会把“没有”显示成“不知道”），不做插值。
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
     * 段 4：服务健康。聚合各服务的 {@code /actuator/health}。
     * 目标清单 = 服务发现中的服务名 + {@code mall.ops.dashboard.services} 里的补充项；
     * 单次探活超时 2 秒，整段结果缓存 30 秒。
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
                // 服务发现本身不可用：下面每个目标都会读成 UNKNOWN，不在这里编一份“全健康”清单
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

    /** 探测单个服务的健康状态；任何拿不到读数的情况都返回 UNKNOWN。 */
    private Map<String, Object> probe(String service) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("service", service);
        row.put("status", "UNKNOWN");
        row.put("latency_ms", null);
        row.put("availability", null); // 没有可用性数据来源，恒为 null，不编一个看似合理的数值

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
                return row; // 拿不到可解析的读数就维持 UNKNOWN，不按状态码反推 DOWN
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
                row.put("latency_ms", elapsedMs); // 填这一次真实量到的往返耗时，没量到就不填
            }
            return row;
        } catch (Exception e) {
            return row; // 超时或连不上 ⇒ 维持 UNKNOWN
        }
    }

    /** 取服务的第一个可用实例；没有服务发现或取不到时返回 null。 */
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

    /** 段 5：修复结果计数，按结果码分列。 */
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
     * 统计窗口内修复执行的六项计数，全部按 finished_at（进入终态的时刻）落在窗口内取。
     * 终结量 = status 属于 {4 VERIFIED, 5 FAILED, 6 ESCALATED}；1/2/3（执行中、校验中、恢复中）
     * 与 202 受理态都不计入分子或分母。
     */
    private long[] repairAggregates(Connection conn, LocalDateTime windowStart, LocalDateTime now)
            throws Exception {
        long[] values = new long[6];
        try (PreparedStatement ps = conn.prepareStatement("SELECT"
                // 成功分子 = status=4 VERIFIED，包含 outcome_code='ALREADY_PAID_OTHER' 的情况：
                // 他方先把问题修好了，业务目标同样达成。already_paid_other 仍单列，但它是 verified 的子集
                // （两列重叠，不要把各列相加）。未生效与不可确认连 VERIFIED 都没到，不计入分子。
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

    /** 段 6：最近十条事件，按 detected_at 倒序，同一时刻按 id 倒序保证顺序稳定。 */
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

    // ---------------- 工具方法 ----------------

    /** 类型分布的时间窗口：总跨度与桶宽，单位都是分钟。 */
    // ---------------- L4b：运行指标 / 数据源健康 / 评测摘要 ----------------

    /**
     * 诊断运行指标（L4b）：窗口统一为数据库时钟的 `[from, to)`，所有比例在分母为 0 时回 null。
     *
     * <p>口径（与 `plan1/补课线/L4-成功率与可观测.md` §5.1 一致）：
     * <ul>
     *   <li>四终态按 `finished_at` 落窗计算；DONE 只称"运行完成"，不是业务成功；</li>
     *   <li>按时收敛分子 = `finished_at <= convergence_deadline_at`，分母 = 截止时间落窗的全部任务
     *       （含未结束/卡住的，⛔ 排除它们）；</li>
     *   <li>排队耗时只用首次领取（`started_at - create_time`）；未领取数单列，不补成 0 秒；</li>
     *   <li>执行耗时按终态分组给 p50/p95/max 与样本数；直接取消的未开始任务不进样本；</li>
     *   <li>恢复/超时按 `terminal_reason` 分组；需人工按 status=5 与已知原因码统计。</li>
     * </ul>
     */
    private Map<String, Object> diagnosisRuntime(Connection conn, LocalDateTime from, LocalDateTime to)
            throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("window", Map.of("from", ISO_SEC.format(from), "to", ISO_SEC.format(to), "basis", "db_now"));
        out.put("generated_at", ISO_SEC.format(LocalDateTime.now()));
        out.put("data_cutoff_at", ISO_SEC.format(dbNow(conn)));

        Map<String, Long> terminal = new LinkedHashMap<>();
        terminal.put("3", 0L);
        terminal.put("4", 0L);
        terminal.put("5", 0L);
        terminal.put("7", 0L);
        long terminalTotal = 0;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT status, COUNT(*) AS n FROM ops_diagnosis_run"
                        + " WHERE status IN (3,4,5,7) AND finished_at >= ? AND finished_at < ?"
                        + " GROUP BY status")) {
            bind(ps, from, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long n = rs.getLong("n");
                    terminal.put(String.valueOf(rs.getInt("status")), n);
                    terminalTotal += n;
                }
            }
        }
        Map<String, Object> terminalView = new LinkedHashMap<>();
        terminalView.put("total", terminalTotal);
        terminalView.put("counts", terminal);
        if (terminalTotal == 0) {
            Map<String, Object> ratios = new LinkedHashMap<>();
            for (String key : terminal.keySet()) {
                ratios.put(key, null);
            }
            terminalView.put("ratios", ratios);
        } else {
            Map<String, Object> ratios = new LinkedHashMap<>();
            for (Map.Entry<String, Long> entry : terminal.entrySet()) {
                ratios.put(entry.getKey(), (double) entry.getValue() / terminalTotal);
            }
            terminalView.put("ratios", ratios);
        }
        out.put("terminal", terminalView);

        long onTimeTotal = 0;
        long onTimeHits = 0;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) AS total,"
                        + " SUM(CASE WHEN finished_at IS NOT NULL AND finished_at <= convergence_deadline_at"
                        + "          THEN 1 ELSE 0 END) AS on_time"
                        + " FROM ops_diagnosis_run"
                        + " WHERE convergence_deadline_at >= ? AND convergence_deadline_at < ?")) {
            bind(ps, from, to);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    onTimeTotal = rs.getLong("total");
                    onTimeHits = rs.getLong("on_time");
                }
            }
        }
        Map<String, Object> onTime = new LinkedHashMap<>();
        onTime.put("numerator", onTimeHits);
        onTime.put("denominator", onTimeTotal);
        onTime.put("ratio", onTimeTotal == 0 ? null : (double) onTimeHits / onTimeTotal);
        out.put("on_time", onTime);

        List<Long> queueSeconds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT create_time, started_at FROM ops_diagnosis_run"
                        + " WHERE started_at IS NOT NULL AND started_at >= ? AND started_at < ?")) {
            bind(ps, from, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp created = rs.getTimestamp("create_time");
                    Timestamp started = rs.getTimestamp("started_at");
                    if (created != null && started != null && !started.before(created)) {
                        queueSeconds.add(Duration.between(created.toLocalDateTime(),
                                started.toLocalDateTime()).getSeconds());
                    }
                }
            }
        }
        long unclaimed = 0;
        Timestamp oldest = null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) AS n, MIN(create_time) AS oldest FROM ops_diagnosis_run WHERE status = 1");
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                unclaimed = rs.getLong("n");
                oldest = rs.getTimestamp("oldest");
            }
        }
        Map<String, Object> queue = new LinkedHashMap<>();
        queue.put("sample", queueSeconds.size());
        queue.put("p50_seconds", percentile(queueSeconds, 0.50));
        queue.put("p95_seconds", percentile(queueSeconds, 0.95));
        queue.put("max_seconds", queueSeconds.stream().mapToLong(Long::longValue).max().orElse(0));
        queue.put("unclaimed", unclaimed);
        queue.put("oldest_wait_seconds", oldest == null ? null
                : Math.max(0, Duration.between(oldest.toLocalDateTime(), dbNow(conn)).getSeconds()));
        out.put("queue", queue);

        Map<String, List<Long>> execution = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT status, started_at, finished_at FROM ops_diagnosis_run"
                        + " WHERE finished_at IS NOT NULL AND finished_at >= ? AND finished_at < ?"
                        + " AND started_at IS NOT NULL")) {
            bind(ps, from, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp started = rs.getTimestamp("started_at");
                    Timestamp finished = rs.getTimestamp("finished_at");
                    if (started == null || finished == null) {
                        continue;
                    }
                    execution.computeIfAbsent(String.valueOf(rs.getInt("status")), key -> new ArrayList<>())
                            .add(Duration.between(started.toLocalDateTime(), finished.toLocalDateTime())
                                    .getSeconds());
                }
            }
        }
        Map<String, Object> executionView = new LinkedHashMap<>();
        for (Map.Entry<String, List<Long>> entry : execution.entrySet()) {
            List<Long> values = entry.getValue();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sample", values.size());
            row.put("p50_seconds", percentile(values, 0.50));
            row.put("p95_seconds", percentile(values, 0.95));
            row.put("max_seconds", values.stream().mapToLong(Long::longValue).max().orElse(0));
            executionView.put(entry.getKey(), row);
        }
        out.put("execution", executionView);

        Map<String, Long> recovery = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT terminal_reason, COUNT(*) AS n FROM ops_diagnosis_run"
                        + " WHERE finished_at >= ? AND finished_at < ? AND terminal_reason IS NOT NULL"
                        + " GROUP BY terminal_reason")) {
            bind(ps, from, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    recovery.put(rs.getString("terminal_reason"), rs.getLong("n"));
                }
            }
        }
        out.put("recovery", Map.of("by_reason", recovery));

        long needsHuman = 0;
        Map<String, Long> needsHumanReasons = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(terminal_reason, 'INSUFFICIENT_EVIDENCE') AS reason, COUNT(*) AS n"
                        + " FROM ops_diagnosis_run"
                        + " WHERE finished_at >= ? AND finished_at < ?"
                        + " AND (status = 5 OR terminal_reason IN"
                        + "      ('UNKNOWN_SCENARIO','REGISTRY_UNAVAILABLE','EVIDENCE_CONFLICT',"
                        + "       'NEEDS_HUMAN','MANUAL_CLASSIFICATION_REQUIRED'))"
                        + " GROUP BY reason")) {
            bind(ps, from, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long n = rs.getLong("n");
                    needsHuman += n;
                    needsHumanReasons.put(rs.getString("reason"), n);
                }
            }
        }
        Map<String, Object> human = new LinkedHashMap<>();
        human.put("count", needsHuman);
        human.put("by_reason", needsHumanReasons);
        out.put("needs_human", human);
        return out;
    }

    /**
     * 数据源/作业健康（L4b+L4c）：作业取自 `ops_job_heartbeat`，源取自最新观察快照。
     * 无心跳、心跳过旧、截止过期都返回非 healthy；⛔ 用 HTTP 探活代替业务采集新鲜度。
     */
    private Map<String, Object> pipelineHealth(Connection conn, LocalDateTime now) throws Exception {
        Map<String, Long> staleAfter = Map.of(
                "ops_worker", 180L, "ops_detect", 180L, "ops_observe", 300L, "ops_health", 120L);
        List<Map<String, Object>> jobs = new ArrayList<>();
        java.util.Set<String> seenJobs = new java.util.HashSet<>();
        boolean degraded = false;
        boolean anyJob = false;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT job_id, instance_id, enabled, last_started_at, last_heartbeat_at,"
                        + " last_success_at, deadline_at, consecutive_failures, backlog, last_error_code"
                        + " FROM ops_job_heartbeat ORDER BY job_id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                anyJob = true;
                String jobId = rs.getString("job_id");
                seenJobs.add(jobId);
                Timestamp heartbeat = rs.getTimestamp("last_heartbeat_at");
                Timestamp success = rs.getTimestamp("last_success_at");
                Timestamp deadline = rs.getTimestamp("deadline_at");
                boolean enabled = rs.getBoolean("enabled");
                long threshold = staleAfter.getOrDefault(jobId, 300L);
                String status;
                String reason;
                if (!enabled) {
                    status = "disabled";
                    reason = "explicitly_disabled";
                } else if (deadline != null && !deadline.toLocalDateTime().isAfter(now)) {
                    status = "stale";
                    reason = "deadline_exceeded";
                } else if (heartbeat == null) {
                    status = "stale";
                    reason = "no_heartbeat";
                } else if (Duration.between(heartbeat.toLocalDateTime(), now).getSeconds() > threshold) {
                    status = "stale";
                    reason = "heartbeat_older_than_" + threshold + "s";
                } else if (success == null) {
                    status = "stale";
                    reason = "no_successful_round";
                } else {
                    status = "healthy";
                    reason = "heartbeat_fresh";
                }
                if ("stale".equals(status) || "missing".equals(status)) {
                    degraded = true;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("job_id", jobId);
                row.put("instance_id", rs.getString("instance_id"));
                row.put("status", status);
                row.put("reason", reason);
                row.put("last_heartbeat_at", heartbeat == null ? null : ISO_SEC.format(heartbeat.toLocalDateTime()));
                row.put("last_success_at", success == null ? null : ISO_SEC.format(success.toLocalDateTime()));
                row.put("lag_seconds", success == null ? null
                        : Math.max(0, Duration.between(success.toLocalDateTime(), now).getSeconds()));
                row.put("backlog", rs.getObject("backlog"));
                row.put("consecutive_failures", rs.getInt("consecutive_failures"));
                row.put("error_code", rs.getString("last_error_code"));
                jobs.add(row);
            }
        }

        // 必检作业没写心跳 = missing（⛔ 没启动自动当停用；⛔ 从列表里消失）
        for (String required : List.of("ops_worker", "ops_detect", "ops_observe")) {
            if (seenJobs.contains(required)) {
                continue;
            }
            degraded = true;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("job_id", required);
            row.put("instance_id", null);
            row.put("status", "missing");
            row.put("reason", "not_registered");
            row.put("last_heartbeat_at", null);
            row.put("last_success_at", null);
            row.put("lag_seconds", null);
            row.put("backlog", null);
            row.put("consecutive_failures", 0);
            row.put("error_code", null);
            jobs.add(row);
        }
        jobs.sort((a, b) -> String.valueOf(a.get("job_id")).compareTo(String.valueOf(b.get("job_id"))));

        List<Map<String, Object>> sources = new ArrayList<>();
        boolean anySource = false;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT s.source, s.completeness, s.observed_at, s.error_code, s.freshness_seconds"
                        + " FROM ops_observation_snapshot s"
                        + " JOIN (SELECT source, MAX(observed_at) AS m FROM ops_observation_snapshot"
                        + "       GROUP BY source) t"
                        + "  ON t.source = s.source AND t.m = s.observed_at"
                        + " ORDER BY s.source");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                anySource = true;
                Timestamp observed = rs.getTimestamp("observed_at");
                String completeness = rs.getString("completeness");
                boolean unhealthy = !"complete".equals(completeness);
                if (unhealthy) {
                    degraded = true;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("source", rs.getString("source"));
                row.put("completeness", completeness);
                row.put("error_code", rs.getString("error_code"));
                row.put("observed_at", observed == null ? null : ISO_SEC.format(observed.toLocalDateTime()));
                row.put("lag_seconds", observed == null ? null
                        : Math.max(0, Duration.between(observed.toLocalDateTime(), now).getSeconds()));
                row.put("freshness_seconds", rs.getObject("freshness_seconds"));
                sources.add(row);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generated_at", ISO_SEC.format(now));
        out.put("jobs", jobs);
        out.put("sources", sources);
        out.put("overall", !anyJob && !anySource ? "unknown" : (degraded ? "degraded" : "healthy"));
        return out;
    }

    /** 评测摘要：本轮没有已发布的真实模型报告 ⇒ null（⛔ 请求看板时临时调模型）。 */
    private Object evaluationSummary() {
        return null;
    }

    private static void bind(PreparedStatement ps, LocalDateTime from, LocalDateTime to) throws Exception {
        ps.setTimestamp(1, Timestamp.valueOf(from));
        ps.setTimestamp(2, Timestamp.valueOf(to));
    }

    /** 分位数：空样本 → null；用最近秩（ceil(q*n)-1），n 很小也不返回 0 冒充读数。 */
    private static Double percentile(List<Long> values, double q) {
        if (values.isEmpty()) {
            return null;
        }
        List<Long> sorted = new ArrayList<>(values);
        java.util.Collections.sort(sorted);
        int index = (int) Math.ceil(q * sorted.size()) - 1;
        index = Math.max(0, Math.min(index, sorted.size() - 1));
        return (double) sorted.get(index);
    }

    private record DistWindow(int spanMinutes, int stepMinutes) {

        /** 桶截断表达式：只可能是这几种静态字符串，用户输入进不了 SQL。 */
        String expression() {
            if (stepMinutes % 60 == 0) {
                return "DATE_FORMAT(detected_at, '" + HOUR_FORMAT + "')";
            }
            return "DATE_FORMAT(detected_at - INTERVAL (MINUTE(detected_at) % " + stepMinutes + ") MINUTE, '"
                    + MINUTE_FORMAT + "')";
        }
    }

    /** Java 侧计算桶起点，必须与 {@link DistWindow#expression()} 的截断方式逐字一致。 */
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

    /** 执行分组查询：{@code format} 非空时它是第一个占位符；时间边界一律走占位符。 */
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

    /** 取数据库当前时间，作为所有统计窗口的锚点，避免受 JVM 时区影响。 */
    private static LocalDateTime dbNow(Connection conn) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("SELECT NOW()"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getObject(1, LocalDateTime.class);
        }
    }

    /** 数据库返回的 "yyyy-MM-dd HH:mm:ss" 字符串转成 ISO8601，桶字段用这个形状。 */
    private static String iso(String dbText) {
        return dbText == null || dbText.isBlank() ? null : dbText.replace(' ', 'T');
    }

    private static String iso(LocalDateTime value) {
        return value == null ? null : ISO_SEC.format(value);
    }
}
