package com.dev.mall.admin.ops.observability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 24 小时 HTTP 5xx 错误率读数的纯计算层（零 SQL、零 IO）。
 *
 * <p>数据源：{@code ops_observation_snapshot} 里 {@code source=jvm / object_type=service /
 * object_id=mall-admin} 的进程指标快照（采集作业每 60 秒一条）。快照里的
 * {@code http.total} 与 {@code http.server_errors} 都是「进程启动至今」的累计计数 ⇒
 * 窗口错误率必须靠同一进程段内两次快照相减（{@code Δserver_errors / Δtotal}），
 * ⛔ 不能直接读快照里的 {@code http.server_error_rate}（那是进程生命周期累计值，不是 24 小时值）。
 *
 * <p>口径（与 {@code mall-ai/app/ops_metric_rules.py} 的 M1 同族）：
 * <ul>
 *   <li>只在同一个 {@code process_started_at} 的连续段里做差；窗口内发生过重启时取最后一段
 *       （更早那段的计数已在重启时归零，不能与最后一段相加）。</li>
 *   <li>负增量（计数器回退）按缺项处理：{@code state=unavailable} + 稳定 {@code reason}。</li>
 *   <li>分母 0 返回 {@code state=no_traffic}、{@code rate=null}，⛔ 不写 0%。</li>
 *   <li>窗口内只有一条快照时：只有 {@code process_started_at} 落在窗口内才允许直接用累计值
 *       （那时累计计数本来就全部发生在窗口内）；否则报 {@code insufficient_snapshots}。</li>
 *   <li>{@code within_threshold} 只在算得出 rate 时有值；判定线 = 传入的 {@code threshold}，
 *       默认值取 {@code mall.ops.dashboard.error-rate-threshold}（与 M1 的 0.05 同值）。</li>
 *   <li>{@code complete} 只表示快照覆盖到窗口末尾附近（差值覆盖 ≥ 24h - 5 分钟），
 *       与「进程运行满 24 小时」是两件事。</li>
 * </ul>
 */
public final class OpsHttpErrorRate {

    static final int WINDOW_HOURS = 24;
    static final String SOURCE_LABEL = "jvm:mall-admin";

    private static final DateTimeFormatter ISO_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final long COMPLETE_TOLERANCE_SECONDS = 300L;
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String STATE_OK = "ok";
    private static final String STATE_NO_TRAFFIC = "no_traffic";
    private static final String STATE_UNAVAILABLE = "unavailable";

    private OpsHttpErrorRate() {
    }

    /**
     * 计算 {@code GET /ops/dashboard} 的 {@code http_error_rate} 块。
     *
     * @param rows        窗口内快照行（每行至少含 {@code observed_at} 与 {@code metrics}）；可为空
     * @param windowStart 窗口起点（与 DB NOW() 同口径的本地时间）
     * @param windowEnd   窗口终点
     * @param threshold   阈值内判定线（0~1 之间的比率）
     */
    public static Map<String, Object> evaluate(List<Map<String, Object>> rows, LocalDateTime windowStart,
                                        LocalDateTime windowEnd, double threshold) {
        List<Point> points = new ArrayList<>();
        boolean hadRows = rows != null && !rows.isEmpty();
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                Point point = parsePoint(row);
                if (point != null) {
                    points.add(point);
                }
            }
        }
        points.sort(Comparator.comparing(Point::observedAt));
        ZoneId zone = ZoneId.systemDefault();
        Instant startInstant = windowStart.atZone(zone).toInstant();
        Instant endInstant = windowEnd.atZone(zone).toInstant();

        Result overall;
        if (!hadRows) {
            overall = unavailable("no_snapshots");
        } else if (points.isEmpty()) {
            overall = unavailable("snapshot_unparseable");
        } else {
            overall = window(points, startInstant, endInstant, true);
        }

        long windowSeconds = Math.max(0L, Duration.between(windowStart, windowEnd).getSeconds());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("window_hours", WINDOW_HOURS);
        out.put("window_start", ISO_SEC.format(windowStart));
        out.put("window_end", ISO_SEC.format(windowEnd));
        out.put("source", SOURCE_LABEL);
        out.put("threshold", threshold);
        out.put("state", overall.state());
        out.put("reason", overall.reason());
        out.put("rate", roundRate(overall.rate()));
        out.put("within_threshold", overall.rate() == null ? null : overall.rate() <= threshold);
        out.put("server_errors", overall.serverErrors());
        out.put("total", overall.total());
        out.put("coverage_seconds", overall.coverageSeconds());
        out.put("complete", overall.coverageSeconds() != null
                && overall.coverageSeconds() >= windowSeconds - COMPLETE_TOLERANCE_SECONDS);
        out.put("trend", trend(points, windowEnd, zone));
        return out;
    }

    /** 按小时铺满 24 个桶；没有可用快照的桶 rate=null（⛔ 补 0、⛔ 省略桶）。 */
    private static List<Map<String, Object>> trend(List<Point> points, LocalDateTime windowEnd, ZoneId zone) {
        LocalDateTime firstBucket = windowEnd.truncatedTo(ChronoUnit.HOURS).minusHours(WINDOW_HOURS - 1L);
        List<Map<String, Object>> buckets = new ArrayList<>(WINDOW_HOURS);
        for (int i = 0; i < WINDOW_HOURS; i++) {
            LocalDateTime bucketStart = firstBucket.plusHours(i);
            LocalDateTime bucketEnd = bucketStart.plusHours(1);
            Result result = window(points,
                    bucketStart.atZone(zone).toInstant(), bucketEnd.atZone(zone).toInstant(), false);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("bucket", ISO_SEC.format(bucketStart));
            row.put("rate", roundRate(result.rate()));
            row.put("total", result.total());
            row.put("server_errors", result.serverErrors());
            buckets.add(row);
        }
        return buckets;
    }

    /**
     * 在 [start, end) 这一时间段内取最后一段同一进程的快照做差。
     */
    private static Result window(List<Point> allPoints, Instant start, Instant end, boolean inclusiveEnd) {
        List<Point> points = new ArrayList<>();
        for (Point point : allPoints) {
            boolean afterStart = !point.observedAt().isBefore(start);
            boolean beforeEnd = inclusiveEnd ? !point.observedAt().isAfter(end) : point.observedAt().isBefore(end);
            if (afterStart && beforeEnd) {
                points.add(point);
            }
        }
        if (points.isEmpty()) {
            return unavailable("no_snapshots");
        }
        String tailKey = points.get(points.size() - 1).processStarted();
        List<Point> group = new ArrayList<>();
        for (Point point : points) {
            if (tailKey.equals(point.processStarted())) {
                group.add(point);
            }
        }
        Point first = group.get(0);
        Point last = group.get(group.size() - 1);
        if (group.size() >= 2) {
            long totalDelta = last.total() - first.total();
            long errorDelta = last.serverErrors() - first.serverErrors();
            if (totalDelta < 0 || errorDelta < 0) {
                return unavailable("counter_delta_negative");
            }
            if (errorDelta > totalDelta) {
                return unavailable("server_errors_exceed_total");
            }
            long coverage = Math.min(durationSeconds(first.observedAt(), last.observedAt()),
                    durationSeconds(start, end));
            if (totalDelta == 0) {
                return new Result(STATE_NO_TRAFFIC, "no_traffic", null, 0L, 0L, coverage);
            }
            return new Result(STATE_OK, null, (double) errorDelta / totalDelta, errorDelta, totalDelta, coverage);
        }
        // 单条快照：只有进程启动时间落在区间起点之后（或等于起点）时，累计计数才全部发生在区间内。
        Instant startedAt = last.processStartedAt();
        if (startedAt != null && !startedAt.isBefore(start)) {
            long total = last.total();
            long errors = last.serverErrors();
            if (errors > total) {
                return unavailable("server_errors_exceed_total");
            }
            long coverage = Math.min(durationSeconds(startedAt, last.observedAt()), durationSeconds(start, end));
            if (total == 0) {
                return new Result(STATE_NO_TRAFFIC, "no_traffic", null, 0L, 0L, coverage);
            }
            return new Result(STATE_OK, null, (double) errors / total, errors, total, coverage);
        }
        return unavailable("insufficient_snapshots");
    }

    private static Point parsePoint(Map<String, Object> row) {
        if (row == null) {
            return null;
        }
        Instant observedAt = toInstant(row.get("observed_at"));
        Object metricsRaw = row.get("metrics");
        if (observedAt == null || metricsRaw == null) {
            return null;
        }
        String metricsText;
        if (metricsRaw instanceof byte[] bytes) {
            metricsText = new String(bytes, StandardCharsets.UTF_8);
        } else {
            metricsText = String.valueOf(metricsRaw);
        }
        try {
            JsonNode root = JSON.readTree(metricsText);
            JsonNode http = root.path("http");
            if (http == null || !http.isObject()) {
                return null;
            }
            JsonNode totalNode = http.get("total");
            JsonNode errorsNode = http.get("server_errors");
            if (totalNode == null || totalNode.isNull() || errorsNode == null || errorsNode.isNull()) {
                return null;
            }
            long total = totalNode.asLong(-1L);
            long errors = errorsNode.asLong(-1L);
            if (total < 0 || errors < 0) {
                return null;
            }
            String startedText = root.path("process_started_at").asText("");
            Instant startedAt = parseInstant(startedText);
            return new Point(observedAt, startedText, startedAt, total, errors);
        } catch (Exception e) {
            return null;
        }
    }

    private static Instant toInstant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (value instanceof LocalDateTime ldt) {
            return ldt.atZone(ZoneId.systemDefault()).toInstant();
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof java.util.Date date) {
            return date.toInstant();
        }
        return parseInstant(String.valueOf(value));
    }

    private static Instant parseInstant(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text.trim());
        } catch (Exception ignore) {
            try {
                return LocalDateTime.parse(text.trim()).atZone(ZoneId.systemDefault()).toInstant();
            } catch (Exception ignoreToo) {
                return null;
            }
        }
    }

    private static long durationSeconds(Instant from, Instant to) {
        long seconds = Duration.between(from, to).getSeconds();
        return Math.max(0L, seconds);
    }

    private static Double roundRate(Double value) {
        if (value == null) {
            return null;
        }
        return Math.round(value * 1_000_000d) / 1_000_000d;
    }

    private static Result unavailable(String reason) {
        return new Result(STATE_UNAVAILABLE, reason, null, null, null, null);
    }

    private record Point(Instant observedAt, String processStarted, Instant processStartedAt,
                         long total, long serverErrors) {
    }

    private record Result(String state, String reason, Double rate, Long serverErrors, Long total,
                          Long coverageSeconds) {
    }
}
