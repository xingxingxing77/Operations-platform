package com.dev.mall.admin.ops.observability;

import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 运维总览的数据库访问层（F-P3-2 从 {@code OpsDashboardController} 原样搬出）。
 *
 * <p>只做两件事：执行只读 SQL、把查询结果整形成六段/运行指标/数据源健康的返回结构。
 * 参数校验、响应信封、错误码、服务健康探测与缓存都在 {@link OpsDashboardService}；本类不记日志、不吞异常。
 *
 * <p>ops_* 表没有 MyBatis 映射，因此直接使用 JDBC；参数一律走占位符，WHERE 片段与 DATE_FORMAT
 * 模板都是静态常量，不拼接用户输入。窗口锚点取数据库的 NOW()，不使用宿主时钟。
 */
@Repository
public class OpsDashboardRepository {

    private static final DateTimeFormatter ISO_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final DateTimeFormatter SQL_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final String HOUR_FORMAT = "%Y-%m-%d %H:00:00";
    private static final String DAY_FORMAT = "%Y-%m-%d 00:00:00";
    private static final String MINUTE_FORMAT = "%Y-%m-%d %H:%i:00";
    /** 活动态事件的状态集合：1、2、3 与升级态 5；终态 4、6、7 不计入。 */
    private static final String ACTIVE_INCIDENT_STATUSES = "1,2,3,5";
    private static final int RECENT_LIMIT = 10;

    private final DataSource dataSource;

    public OpsDashboardRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** 一次总览的所有查询共用同一条连接，保证各段看到同一时刻的库。 */
    public Connection open() throws SQLException {
        return dataSource.getConnection();
    }

    /** 段 1：活动态事件数（当前值，不受窗口限制）、当日新建数、窗口内修复成功率、窗口内平均处理时长。 */
    public Map<String, Object> kpis(Connection conn, LocalDateTime now, LocalDateTime windowStart,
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

    /**
     * 24 小时 HTTP 5xx 错误率读数用的快照行：只取 mall-admin 自己的 jvm 指标快照，
     * 跳过采集失败或不可用的行。只读，窗口过滤在 SQL 侧完成。
     */
    public List<Map<String, Object>> httpErrorRateSnapshots(Connection conn, LocalDateTime from, LocalDateTime to)
            throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT observed_at, metrics FROM ops_observation_snapshot"
                        + " WHERE source = 'jvm' AND object_type = 'service' AND object_id = 'mall-admin'"
                        + " AND observed_at >= ? AND observed_at <= ?"
                        + " AND completeness <> 'unavailable' AND error_code IS NULL AND metrics IS NOT NULL"
                        + " ORDER BY observed_at ASC, id ASC")) {
            bind(ps, from, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    Timestamp observed = rs.getTimestamp("observed_at");
                    row.put("observed_at", observed == null ? null : observed.toLocalDateTime());
                    row.put("metrics", rs.getString("metrics"));
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    /** 段 2：事件趋势。桶粒度随 range 变化（24h 按小时、7d 按天），字段名为 bucket。 */
    public List<Map<String, Object>> trend(Connection conn, LocalDateTime now, int rangeHours) throws Exception {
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

    /** 段 3 的公共桶骨架：{@code type_distribution} 与 {@code severity_distribution} 共用同一组边界。 */
    private record BucketWindow(LocalDateTime first, LocalDateTime end, int buckets) {
    }

    private static BucketWindow bucketWindow(LocalDateTime now, DistWindow dist) {
        int buckets = dist.spanMinutes() / dist.stepMinutes();
        LocalDateTime lastStart = truncate(now, dist);
        LocalDateTime first = lastStart.minus((long) (buckets - 1) * dist.stepMinutes(), ChronoUnit.MINUTES);
        LocalDateTime end = lastStart.plusMinutes(dist.stepMinutes());
        return new BucketWindow(first, end, buckets);
    }

    /**
     * 段 3：事件类型分布，只受 distWindow 影响。窗口内出现过的每个类型都会铺满整段桶，
     * 空桶照常输出（少画一格会把"没有"显示成"不知道"），不做插值。
     */
    public List<Map<String, Object>> typeDistribution(Connection conn, LocalDateTime now, DistWindow dist)
            throws Exception {
        BucketWindow window = bucketWindow(now, dist);

        Map<String, Map<String, Long>> perType = new TreeMap<>();
        readGrouped(conn, "SELECT " + dist.expression() + ", type, COUNT(*) FROM ops_incident"
                        + " WHERE detected_at >= ? AND detected_at < ? GROUP BY 1, 2",
                null, window.first(), window.end(), rs -> perType
                        .computeIfAbsent(rs.getString(2), k -> new LinkedHashMap<>())
                        .merge(rs.getString(1), rs.getLong(3), Long::sum));

        List<Map<String, Object>> distribution = new ArrayList<>();
        for (Map.Entry<String, Map<String, Long>> entry : perType.entrySet()) {
            for (int i = 0; i < window.buckets(); i++) {
                String bucket = SQL_SEC.format(window.first().plusMinutes((long) i * dist.stepMinutes()));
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
     * 错误分布严重度维度（E-P4）：与 {@link #typeDistribution} 共用同一窗口/桶骨架，
     * 固定 4 档（severity 1~4）× 12 桶 = 48 行，按严重度升序再按桶升序，空桶 count=0。
     */
    public List<Map<String, Object>> severityDistribution(Connection conn, LocalDateTime now, DistWindow dist)
            throws Exception {
        BucketWindow window = bucketWindow(now, dist);

        Map<Integer, Map<String, Long>> perSeverity = new TreeMap<>();
        for (int severity = 1; severity <= 4; severity++) {
            perSeverity.put(severity, new LinkedHashMap<>());
        }
        readGrouped(conn, "SELECT " + dist.expression() + ", severity, COUNT(*) FROM ops_incident"
                        + " WHERE detected_at >= ? AND detected_at < ? GROUP BY 1, 2",
                null, window.first(), window.end(), rs -> {
                    int severity = rs.getInt(2);
                    if (perSeverity.containsKey(severity)) {
                        perSeverity.get(severity).merge(rs.getString(1), rs.getLong(3), Long::sum);
                    }
                });

        List<Map<String, Object>> distribution = new ArrayList<>();
        for (Map.Entry<Integer, Map<String, Long>> entry : perSeverity.entrySet()) {
            for (int i = 0; i < window.buckets(); i++) {
                String bucket = SQL_SEC.format(window.first().plusMinutes((long) i * dist.stepMinutes()));
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("bucket", iso(bucket));
                row.put("severity", entry.getKey());
                row.put("count", entry.getValue().getOrDefault(bucket, 0L));
                distribution.add(row);
            }
        }
        return distribution;
    }

    /**
     * 统计窗口内修复执行的六项计数，全部按 finished_at（进入终态的时刻）落在窗口内取。
     * 终结量 = status 属于 {4 VERIFIED, 5 FAILED, 6 ESCALATED}；1/2/3（执行中、校验中、恢复中）
     * 与 202 受理态都不计入分子或分母。
     */
    public long[] repairAggregates(Connection conn, LocalDateTime windowStart, LocalDateTime now)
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
    public List<Map<String, Object>> recent(Connection conn) throws Exception {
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

    /**
     * 异常事件中心扩展指标（E-P3）：全部窗口与日期边界都以传入的数据库 {@code now} 为锚点。
     *
     * <p>空样本一律返回 {@code null}（不补 0）；{@code open_by_severity} 四键固定输出、缺档补 0；
     * {@code avg_handle_minutes_delta} 用与 {@code kpis.avg_handle_minutes} 相同的当前窗口算法，
     * 避免与总览 KPI 出现两套读数；趋势固定最近 7 个自然日，不受 {@code rangeHours} 影响。
     */
    public Map<String, Object> incidentMetrics(Connection conn, LocalDateTime now, int rangeHours) throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();

        Map<String, Long> openBySeverity = new LinkedHashMap<>();
        openBySeverity.put("1", 0L);
        openBySeverity.put("2", 0L);
        openBySeverity.put("3", 0L);
        openBySeverity.put("4", 0L);
        long openNow = 0L;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT severity, COUNT(*) AS n FROM ops_incident"
                        + " WHERE status IN (" + ACTIVE_INCIDENT_STATUSES + ") GROUP BY severity");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long n = rs.getLong("n");
                openNow += n;
                String key = String.valueOf(rs.getInt("severity"));
                if (openBySeverity.containsKey(key)) {
                    openBySeverity.put(key, n);
                }
            }
        }
        out.put("open_by_severity", openBySeverity);

        LocalDateTime yesterday = now.minusDays(1);
        long openYesterday = queryLong(conn,
                "SELECT COUNT(*) FROM ops_incident WHERE detected_at <= ?"
                        + " AND (resolved_at IS NULL OR resolved_at > ?)",
                yesterday, yesterday);
        out.put("open_yesterday", openYesterday);
        out.put("open_delta_yesterday", openNow - openYesterday);

        LocalDateTime windowStart = now.minusHours(rangeHours);
        LocalDateTime prevStart = windowStart.minusHours(rangeHours);
        Double currentAvg = averageHandleMinutes(conn, windowStart, now, true);
        Double prevAvg = averageHandleMinutes(conn, prevStart, windowStart, false);
        out.put("avg_handle_minutes_prev", prevAvg);
        out.put("avg_handle_minutes_delta",
                currentAvg == null || prevAvg == null ? null : round2(currentAvg - prevAvg));
        out.put("avg_handle_trend", handleTrend(conn, now));

        LocalDateTime weekStart = now.toLocalDate().with(DayOfWeek.MONDAY).atStartOfDay();
        LocalDateTime lastWeekStart = weekStart.minusWeeks(1);
        long weekEvents = 0L;
        long weekResolved = 0L;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*), COALESCE(SUM(resolved_at IS NOT NULL), 0) FROM ops_incident"
                        + " WHERE detected_at >= ? AND detected_at <= ?")) {
            ps.setTimestamp(1, Timestamp.valueOf(weekStart));
            ps.setTimestamp(2, Timestamp.valueOf(now));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                weekEvents = rs.getLong(1);
                weekResolved = rs.getLong(2);
            }
        }
        long lastWeekEvents = queryLong(conn,
                "SELECT COUNT(*) FROM ops_incident WHERE detected_at >= ? AND detected_at < ?",
                lastWeekStart, weekStart);
        out.put("week_events", weekEvents);
        out.put("week_resolved", weekResolved);
        out.put("last_week_events", lastWeekEvents);
        out.put("week_delta_events", weekEvents - lastWeekEvents);
        out.put("week_resolved_rate", weekEvents == 0 ? null : (double) weekResolved / weekEvents);
        return out;
    }

    /** 事件处理时长均值：{@code resolved_at} 落窗的样本取 TIMESTAMPDIFF(MINUTE, detected_at, resolved_at)，无样本 null。 */
    private static Double averageHandleMinutes(Connection conn, LocalDateTime from, LocalDateTime to,
                                               boolean inclusiveEnd) throws Exception {
        String sql = "SELECT AVG(CASE WHEN resolved_at IS NOT NULL AND detected_at IS NOT NULL"
                + " AND resolved_at >= ? AND resolved_at " + (inclusiveEnd ? "<=" : "<") + " ?"
                + " THEN TIMESTAMPDIFF(MINUTE, detected_at, resolved_at) END) FROM ops_incident";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.valueOf(from));
            ps.setTimestamp(2, Timestamp.valueOf(to));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                double value = rs.getDouble(1);
                return rs.wasNull() ? null : round2(value);
            }
        }
    }

    /** 固定最近 7 个自然日（含今天）的每日平均处理时长；空日保持 null（⛔ 补 0），按日期升序。 */
    private static List<Map<String, Object>> handleTrend(Connection conn, LocalDateTime now) throws Exception {
        LocalDate firstDay = now.toLocalDate().minusDays(6);
        LocalDateTime first = firstDay.atStartOfDay();
        LocalDateTime end = firstDay.plusDays(7).atStartOfDay();
        Map<String, Double> byDay = new LinkedHashMap<>();
        for (int i = 0; i < 7; i++) {
            byDay.put(SQL_SEC.format(first.plusDays(i)), null);
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT DATE_FORMAT(resolved_at, ?) AS bucket,"
                        + " AVG(TIMESTAMPDIFF(MINUTE, detected_at, resolved_at)) AS avg_minutes"
                        + " FROM ops_incident WHERE resolved_at IS NOT NULL AND detected_at IS NOT NULL"
                        + " AND resolved_at >= ? AND resolved_at < ? GROUP BY 1")) {
            ps.setString(1, DAY_FORMAT);
            ps.setTimestamp(2, Timestamp.valueOf(first));
            ps.setTimestamp(3, Timestamp.valueOf(end));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String bucket = rs.getString("bucket");
                    if (byDay.containsKey(bucket)) {
                        double avg = rs.getDouble("avg_minutes");
                        byDay.put(bucket, rs.wasNull() ? null : round2(avg));
                    }
                }
            }
        }
        List<Map<String, Object>> trend = new ArrayList<>(7);
        for (Map.Entry<String, Double> entry : byDay.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("bucket", iso(entry.getKey()));
            row.put("avg_handle_minutes", entry.getValue());
            trend.add(row);
        }
        return trend;
    }

    private static long queryLong(Connection conn, String sql, LocalDateTime... params) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setTimestamp(i + 1, Timestamp.valueOf(params[i]));
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static double round2(double value) {
        return Math.round(value * 100) / 100.0;
    }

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
    public Map<String, Object> diagnosisRuntime(Connection conn, LocalDateTime from, LocalDateTime to)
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
    public Map<String, Object> pipelineHealth(Connection conn, LocalDateTime now) throws Exception {
        Map<String, Long> staleAfter = Map.of(
                "ops_worker", 180L, "ops_detect", 180L, "ops_observe", 300L, "ops_health", 120L);
        List<Map<String, Object>> jobs = new ArrayList<>();
        Set<String> seenJobs = new HashSet<>();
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
        Collections.sort(sorted);
        int index = (int) Math.ceil(q * sorted.size()) - 1;
        index = Math.max(0, Math.min(index, sorted.size() - 1));
        return (double) sorted.get(index);
    }

    /** 类型分布的时间窗口：总跨度与桶宽，单位都是分钟。 */
    public record DistWindow(int spanMinutes, int stepMinutes) {

        /** 桶截断表达式：只可能是这几种静态字符串，用户输入进不了 SQL。 */
        public String expression() {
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
    public LocalDateTime dbNow(Connection conn) throws Exception {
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
