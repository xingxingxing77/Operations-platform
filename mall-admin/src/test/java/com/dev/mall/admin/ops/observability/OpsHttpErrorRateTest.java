package com.dev.mall.admin.ops.observability;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 24 小时 HTTP 5xx 错误率纯计算层的判据（不连库、不启动容器）。
 *
 * <p>钉的是「读不到 / 无流量 / 计数器回退 / 进程重启 / 单条快照」这五种边界下，
 * 返回值不能把缺项念成 0%、也不能拿进程生命周期的累计值冒充 24 小时窗口值。
 */
class OpsHttpErrorRateTest {

    private static final LocalDateTime END = LocalDateTime.of(2026, 12, 16, 10, 0);
    private static final LocalDateTime START = END.minusHours(24);
    private static final double THRESHOLD = 0.05d;
    private static final String OLD_PROCESS = "2026-01-01T00:00:00Z";

    private static Map<String, Object> snap(LocalDateTime observedAt, String startedAt, long total, long errors) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("observed_at", observedAt);
        row.put("metrics", "{\"process_started_at\":\"" + startedAt + "\",\"http\":{\"total\":" + total
                + ",\"server_errors\":" + errors + "}}");
        return row;
    }

    private static String instantAt(LocalDateTime local) {
        return local.atZone(ZoneId.systemDefault()).toInstant().toString();
    }

    private static Map<String, Object> bucket(Map<String, Object> result, String bucketLabel) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> trend = (List<Map<String, Object>>) result.get("trend");
        return trend.stream().filter(row -> bucketLabel.equals(row.get("bucket"))).findFirst()
                .orElseThrow(() -> new AssertionError("缺少桶 " + bucketLabel));
    }

    @Test
    void computesWindowDeltaAndWithinThreshold() {
        List<Map<String, Object>> rows = List.of(
                snap(START, OLD_PROCESS, 1000, 10),
                snap(END, OLD_PROCESS, 11000, 22));
        Map<String, Object> result = OpsHttpErrorRate.evaluate(rows, START, END, THRESHOLD);

        assertThat(result.get("state")).isEqualTo("ok");
        assertThat(result.get("reason")).isNull();
        assertThat(result.get("rate")).isEqualTo(0.0012d);
        assertThat(result.get("within_threshold")).isEqualTo(true);
        assertThat(result.get("total")).isEqualTo(10000L);
        assertThat(result.get("server_errors")).isEqualTo(12L);
        assertThat(result.get("coverage_seconds")).isEqualTo(86400L);
        assertThat(result.get("complete")).isEqualTo(true);
        assertThat(result.get("window_hours")).isEqualTo(24);
        assertThat(result.get("threshold")).isEqualTo(THRESHOLD);
        assertThat(result.get("source")).isEqualTo("jvm:mall-admin");
    }

    @Test
    void rateAtThresholdIsWithinBoundaryAboveIsNot() {
        Map<String, Object> at = OpsHttpErrorRate.evaluate(List.of(
                snap(START, OLD_PROCESS, 0, 0),
                snap(END, OLD_PROCESS, 1000, 50)), START, END, THRESHOLD);
        assertThat(at.get("rate")).isEqualTo(0.05d);
        assertThat(at.get("within_threshold")).isEqualTo(true);

        Map<String, Object> above = OpsHttpErrorRate.evaluate(List.of(
                snap(START, OLD_PROCESS, 0, 0),
                snap(END, OLD_PROCESS, 1000, 51)), START, END, THRESHOLD);
        assertThat(above.get("within_threshold")).isEqualTo(false);
    }

    @Test
    void noSnapshotsReturnsUnavailableWith24EmptyBuckets() {
        Map<String, Object> result = OpsHttpErrorRate.evaluate(List.of(), START, END, THRESHOLD);

        assertThat(result.get("state")).isEqualTo("unavailable");
        assertThat(result.get("reason")).isEqualTo("no_snapshots");
        assertThat(result.get("rate")).isNull();
        assertThat(result.get("within_threshold")).isNull();
        assertThat(result.get("complete")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> trend = (List<Map<String, Object>>) result.get("trend");
        assertThat(trend).hasSize(24);
        assertThat(trend).allSatisfy(row -> assertThat(row.get("rate")).isNull());
    }

    @Test
    void singleSnapshotStartedInsideWindowUsesAbsoluteCounters() {
        LocalDateTime startedLocal = START.plusHours(1);
        List<Map<String, Object>> rows = List.of(
                snap(END, instantAt(startedLocal), 1000, 5));
        Map<String, Object> result = OpsHttpErrorRate.evaluate(rows, START, END, THRESHOLD);

        assertThat(result.get("state")).isEqualTo("ok");
        assertThat(result.get("rate")).isEqualTo(0.005d);
        assertThat(result.get("total")).isEqualTo(1000L);
        assertThat(result.get("server_errors")).isEqualTo(5L);
        assertThat(result.get("complete")).isEqualTo(false); // 只覆盖 23 小时，不算完整 24h
    }

    @Test
    void singleSnapshotStartedBeforeWindowIsInsufficient() {
        Map<String, Object> result = OpsHttpErrorRate.evaluate(
                List.of(snap(END, OLD_PROCESS, 1000, 5)), START, END, THRESHOLD);

        assertThat(result.get("state")).isEqualTo("unavailable");
        assertThat(result.get("reason")).isEqualTo("insufficient_snapshots");
        assertThat(result.get("rate")).isNull();
        assertThat(result.get("within_threshold")).isNull();
    }

    @Test
    void negativeCounterDeltaFailsClosed() {
        Map<String, Object> result = OpsHttpErrorRate.evaluate(List.of(
                snap(START, OLD_PROCESS, 1000, 10),
                snap(END, OLD_PROCESS, 900, 4)), START, END, THRESHOLD);

        assertThat(result.get("state")).isEqualTo("unavailable");
        assertThat(result.get("reason")).isEqualTo("counter_delta_negative");
        assertThat(result.get("rate")).isNull();
    }

    @Test
    void serverErrorsExceedingTotalFailsClosed() {
        Map<String, Object> result = OpsHttpErrorRate.evaluate(List.of(
                snap(START, OLD_PROCESS, 1000, 10),
                snap(END, OLD_PROCESS, 1010, 30)), START, END, THRESHOLD);

        assertThat(result.get("state")).isEqualTo("unavailable");
        assertThat(result.get("reason")).isEqualTo("server_errors_exceed_total");
        assertThat(result.get("rate")).isNull();
    }

    @Test
    void zeroTrafficIsNoTrafficNotNullZeroRate() {
        Map<String, Object> result = OpsHttpErrorRate.evaluate(List.of(
                snap(START, OLD_PROCESS, 100, 5),
                snap(END, OLD_PROCESS, 100, 5)), START, END, THRESHOLD);

        assertThat(result.get("state")).isEqualTo("no_traffic");
        assertThat(result.get("reason")).isEqualTo("no_traffic");
        assertThat(result.get("rate")).isNull();
        assertThat(result.get("within_threshold")).isNull();
        assertThat(result.get("total")).isEqualTo(0L);
        assertThat(result.get("server_errors")).isEqualTo(0L);
    }

    @Test
    void restartUsesTheLastProcessSegmentOnly() {
        LocalDateTime restartAt = START.plusHours(10);
        String newProcess = instantAt(restartAt);
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(snap(START.plusHours(1), OLD_PROCESS, 500, 5));
        rows.add(snap(restartAt.plusHours(1), newProcess, 100, 1));
        rows.add(snap(restartAt.plusHours(2), newProcess, 1100, 4));
        Map<String, Object> result = OpsHttpErrorRate.evaluate(rows, START, END, THRESHOLD);

        assertThat(result.get("state")).isEqualTo("ok");
        assertThat(result.get("total")).isEqualTo(1000L);   // 只算新进程段
        assertThat(result.get("server_errors")).isEqualTo(3L);
        assertThat(result.get("rate")).isEqualTo(0.003d);
        assertThat(result.get("complete")).isEqualTo(false);
    }

    @Test
    void trendHas24HourlyBucketsAndNullForEmptyBuckets() {
        LocalDateTime bucketStart = LocalDateTime.of(2026, 12, 16, 9, 0);
        List<Map<String, Object>> rows = List.of(
                snap(bucketStart.plusMinutes(10), OLD_PROCESS, 100, 1),
                snap(bucketStart.plusMinutes(50), OLD_PROCESS, 600, 4));
        Map<String, Object> result = OpsHttpErrorRate.evaluate(rows, START, END, THRESHOLD);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> trend = (List<Map<String, Object>>) result.get("trend");
        assertThat(trend).hasSize(24);
        Map<String, Object> nine = bucket(result, "2026-12-16T09:00:00");
        assertThat(nine.get("rate")).isEqualTo(0.006d);
        assertThat(nine.get("total")).isEqualTo(500L);
        assertThat(nine.get("server_errors")).isEqualTo(3L);
        Map<String, Object> ten = bucket(result, "2026-12-16T10:00:00");
        assertThat(ten.get("rate")).isNull();
    }

    @Test
    void invalidMetricsRowsYieldSnapshotUnparseable() {
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("observed_at", END);
        bad.put("metrics", "{\"http\":{\"total\":null}}");
        Map<String, Object> result = OpsHttpErrorRate.evaluate(List.of(bad), START, END, THRESHOLD);

        assertThat(result.get("state")).isEqualTo("unavailable");
        assertThat(result.get("reason")).isEqualTo("snapshot_unparseable");
        assertThat(result.get("rate")).isNull();
    }
}
