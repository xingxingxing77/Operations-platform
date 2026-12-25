package com.dev.mall.admin.ops.observability;

import com.dev.mall.admin.shared.observability.TraceStore;
import com.dev.mall.admin.shared.observability.TraceWindowStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 按服务指标时序聚合纯函数（T-P2）：
 * <ol>
 *   <li>固定桶骨架（15/12/24/24）与桶边界归属（左闭右开、窗口外排除）；空桶计数 0、错误率与分位 null；</li>
 *   <li>多桶样本的错误/分位与手算一致；duration_us<=0 不冒充 0ms 延迟；</li>
 *   <li>others_series 排除目标服务并聚合其余服务；目标服务无样本时 series 全空桶；</li>
 *   <li>dependencies 与 T-P1 的边同源、按 calls 降序同 calls 按服务名升序；</li>
 *   <li>重复 trace/span 去重、非法 start_at 记 warning、缺父 span warning 透传。</li>
 * </ol>
 *
 * <p>本类不启动容器、不连库、不连 Zipkin。
 */
@DisplayName("T-P2 按服务指标时序聚合器")
class ServiceMetricsAggregatorTest {

    private static final Instant START = Instant.parse("2026-12-17T12:00:00Z");
    private static final Instant END = START.plusSeconds(900);

    private static TraceStore.SpanView span(String id, String parentId, String service, String startAt,
                                           long durationUs, Map<String, String> tags) {
        return new TraceStore.SpanView(id, parentId, service, "op", startAt, durationUs, "SERVER", tags);
    }

    private static TraceWindowStore.WindowTrace trace(String traceId, TraceStore.SpanView... spans) {
        return new TraceWindowStore.WindowTrace(traceId, List.of(spans));
    }

    @Test
    @DisplayName("固定桶骨架与边界归属：左闭右开、窗口外排除、空桶 null")
    void fixedBucketSkeletonAndBoundaryAttribution() {
        TraceWindowStore.WindowTrace t = trace("t1",
                span("s1", null, "mall-portal", "2026-12-17T12:00:00.000Z", 10_000L, Map.of()),
                span("s2", null, "mall-portal", "2026-12-17T12:00:59.999Z", 20_000L, Map.of("error", "true")),
                span("s3", null, "mall-portal", "2026-12-17T12:01:00.000Z", 30_000L, Map.of()),
                span("s4", null, "mall-portal", "2026-12-17T12:14:59.999Z", 40_000L,
                        Map.of("http.status_code", "500")),
                span("s5", null, "mall-portal", "2026-12-17T12:15:00.000Z", 50_000L, Map.of()),
                span("s6", null, "mall-portal", "2026-12-17T11:59:59.999Z", 60_000L, Map.of()),
                span("g1", null, "mall-gateway", "2026-12-17T12:00:10.000Z", 5_000L, Map.of()),
                span("g2", null, "mall-gateway", "2026-12-17T12:01:30.000Z", 15_000L, Map.of("error", "true")));

        ServiceMetricsAggregator.Result result =
                ServiceMetricsAggregator.aggregate(List.of(t), "mall-portal", START, END, 60, 15);

        assertThat(result.series()).hasSize(15);
        assertThat(result.others_series()).hasSize(15);
        assertThat(result.traces_scanned()).isEqualTo(1);
        assertThat(result.dependencies()).isEmpty();
        assertThat(result.warnings()).isEmpty();

        ServiceMetricsAggregator.BucketMetric first = result.series().get(0);
        assertThat(first.bucket_start()).isEqualTo("2026-12-17T12:00:00Z");
        assertThat(first.requests()).isEqualTo(2);
        assertThat(first.error_count()).isEqualTo(1);
        assertThat(first.error_rate()).isEqualTo(0.5);
        assertThat(first.p50_ms()).isEqualTo(10.0);
        assertThat(first.p90_ms()).isEqualTo(20.0);
        assertThat(first.p99_ms()).isEqualTo(20.0);

        ServiceMetricsAggregator.BucketMetric second = result.series().get(1);
        assertThat(second.bucket_start()).isEqualTo("2026-12-17T12:01:00Z");
        assertThat(second.requests()).isEqualTo(1);
        assertThat(second.error_count()).isZero();
        assertThat(second.error_rate()).isEqualTo(0.0);
        assertThat(second.p50_ms()).isEqualTo(30.0);
        assertThat(second.p90_ms()).isEqualTo(30.0);
        assertThat(second.p99_ms()).isEqualTo(30.0);

        ServiceMetricsAggregator.BucketMetric last = result.series().get(14);
        assertThat(last.bucket_start()).isEqualTo("2026-12-17T12:14:00Z");
        assertThat(last.requests()).isEqualTo(1);
        assertThat(last.error_count()).isEqualTo(1);
        assertThat(last.error_rate()).isEqualTo(1.0);
        assertThat(last.p50_ms()).isEqualTo(40.0);
        assertThat(last.p90_ms()).isEqualTo(40.0);
        assertThat(last.p99_ms()).isEqualTo(40.0);

        for (int i = 2; i <= 13; i++) {
            ServiceMetricsAggregator.BucketMetric empty = result.series().get(i);
            assertThat(empty.requests()).as("bucket " + i).isZero();
            assertThat(empty.error_count()).as("bucket " + i).isZero();
            assertThat(empty.error_rate()).as("bucket " + i).isNull();
            assertThat(empty.p50_ms()).as("bucket " + i).isNull();
            assertThat(empty.p90_ms()).as("bucket " + i).isNull();
            assertThat(empty.p99_ms()).as("bucket " + i).isNull();
        }

        ServiceMetricsAggregator.BucketMetric other0 = result.others_series().get(0);
        assertThat(other0.bucket_start()).isEqualTo("2026-12-17T12:00:00Z");
        assertThat(other0.requests()).isEqualTo(1);
        assertThat(other0.error_count()).isZero();
        assertThat(other0.error_rate()).isEqualTo(0.0);
        assertThat(other0.p50_ms()).isEqualTo(5.0);
        assertThat(other0.p90_ms()).isEqualTo(5.0);
        assertThat(other0.p99_ms()).isEqualTo(5.0);

        ServiceMetricsAggregator.BucketMetric other1 = result.others_series().get(1);
        assertThat(other1.requests()).isEqualTo(1);
        assertThat(other1.error_count()).isEqualTo(1);
        assertThat(other1.error_rate()).isEqualTo(1.0);
        assertThat(other1.p50_ms()).isEqualTo(15.0);
        assertThat(other1.p90_ms()).isEqualTo(15.0);
        assertThat(other1.p99_ms()).isEqualTo(15.0);

        ServiceMetricsAggregator.BucketMetric other2 = result.others_series().get(2);
        assertThat(other2.requests()).isZero();
        assertThat(other2.error_rate()).isNull();
        assertThat(other2.p50_ms()).isNull();
    }

    @Test
    @DisplayName("固定桶数：15m→15、1h→12、6h→24、24h→24；空样本全部空桶")
    void fixedBucketCountsForAllWindows() {
        int[][] specs = {
                {60, 15},
                {300, 12},
                {900, 24},
                {3600, 24},
        };
        for (int[] spec : specs) {
            int step = spec[0];
            int count = spec[1];
            Instant end = START.plusSeconds((long) step * count);
            ServiceMetricsAggregator.Result result =
                    ServiceMetricsAggregator.aggregate(List.of(), "mall-gateway", START, end, step, count);
            assertThat(result.series()).as("series " + step).hasSize(count);
            assertThat(result.others_series()).as("others " + step).hasSize(count);
            assertThat(result.dependencies()).isEmpty();
            assertThat(result.traces_scanned()).isZero();
            assertThat(result.warnings()).isEmpty();
            for (ServiceMetricsAggregator.BucketMetric bucket : result.series()) {
                assertThat(bucket.requests()).isZero();
                assertThat(bucket.error_count()).isZero();
                assertThat(bucket.error_rate()).isNull();
                assertThat(bucket.p50_ms()).isNull();
                assertThat(bucket.p90_ms()).isNull();
                assertThat(bucket.p99_ms()).isNull();
            }
            assertThat(result.series().get(0).bucket_start()).isEqualTo(START.toString());
            assertThat(result.series().get(count - 1).bucket_start())
                    .isEqualTo(START.plusSeconds((long) (count - 1) * step).toString());
        }
    }

    @Test
    @DisplayName("多桶样本：错误率 4 位、毫秒分位 2 位、无有效耗时样本为 null")
    void multiBucketMetricsAndZeroDuration() {
        TraceWindowStore.WindowTrace t = trace("t1",
                span("z1", null, "svc", "2026-12-17T12:02:10Z", 0L, Map.of("error", "true")),
                span("z2", null, "svc", "2026-12-17T12:02:20Z", 1_500L, Map.of()),
                span("r1", null, "svc", "2026-12-17T12:03:10Z", 12_346L, Map.of()),
                span("e1", null, "svc", "2026-12-17T12:04:10Z", 1_000L, Map.of("error", "true")),
                span("e2", null, "svc", "2026-12-17T12:04:20Z", 2_000L, Map.of()),
                span("e3", null, "svc", "2026-12-17T12:04:30Z", 3_000L, Map.of()));

        ServiceMetricsAggregator.Result result =
                ServiceMetricsAggregator.aggregate(List.of(t), "svc", START, END, 60, 15);

        ServiceMetricsAggregator.BucketMetric bucket2 = result.series().get(2);
        assertThat(bucket2.requests()).isEqualTo(2);
        assertThat(bucket2.error_count()).isEqualTo(1);
        assertThat(bucket2.error_rate()).isEqualTo(0.5);
        assertThat(bucket2.p50_ms()).isEqualTo(1.5);
        assertThat(bucket2.p90_ms()).isEqualTo(1.5);
        assertThat(bucket2.p99_ms()).isEqualTo(1.5);

        ServiceMetricsAggregator.BucketMetric bucket3 = result.series().get(3);
        assertThat(bucket3.requests()).isEqualTo(1);
        assertThat(bucket3.error_count()).isZero();
        assertThat(bucket3.error_rate()).isEqualTo(0.0);
        assertThat(bucket3.p50_ms()).isEqualTo(12.35);
        assertThat(bucket3.p90_ms()).isEqualTo(12.35);
        assertThat(bucket3.p99_ms()).isEqualTo(12.35);

        ServiceMetricsAggregator.BucketMetric bucket4 = result.series().get(4);
        assertThat(bucket4.requests()).isEqualTo(3);
        assertThat(bucket4.error_count()).isEqualTo(1);
        assertThat(bucket4.error_rate()).isEqualTo(0.3333);
        assertThat(bucket4.p50_ms()).isEqualTo(2.0);
        assertThat(bucket4.p90_ms()).isEqualTo(3.0);
        assertThat(bucket4.p99_ms()).isEqualTo(3.0);

        // 只有零耗时 span 的桶：requests 计数但分位 null（⛔ 用 0ms 冒充）
        TraceWindowStore.WindowTrace zeroOnly = trace("t2",
                span("o1", null, "zero-svc", "2026-12-17T12:05:10Z", 0L, Map.of()));
        ServiceMetricsAggregator.Result zeroResult =
                ServiceMetricsAggregator.aggregate(List.of(zeroOnly), "zero-svc", START, END, 60, 15);
        ServiceMetricsAggregator.BucketMetric zeroBucket = zeroResult.series().get(5);
        assertThat(zeroBucket.requests()).isEqualTo(1);
        assertThat(zeroBucket.error_count()).isZero();
        assertThat(zeroBucket.error_rate()).isEqualTo(0.0);
        assertThat(zeroBucket.p50_ms()).isNull();
        assertThat(zeroBucket.p90_ms()).isNull();
        assertThat(zeroBucket.p99_ms()).isNull();
    }

    @Test
    @DisplayName("others_series 排除目标服务并聚合其余服务；目标无样本时 series 全空桶")
    void othersSeriesExcludesTarget() {
        TraceWindowStore.WindowTrace t = trace("t1",
                span("p1", null, "mall-portal", "2026-12-17T12:00:10Z", 10_000L, Map.of()),
                span("p2", null, "mall-portal", "2026-12-17T12:00:20Z", 20_000L, Map.of("error", "true")),
                span("g1", null, "mall-gateway", "2026-12-17T12:00:30Z", 5_000L, Map.of()),
                span("a1", null, "mall-admin", "2026-12-17T12:00:40Z", 7_000L, Map.of("error", "true")));

        ServiceMetricsAggregator.Result result =
                ServiceMetricsAggregator.aggregate(List.of(t), "mall-portal", START, END, 60, 15);

        ServiceMetricsAggregator.BucketMetric series0 = result.series().get(0);
        assertThat(series0.requests()).isEqualTo(2);
        assertThat(series0.error_count()).isEqualTo(1);
        assertThat(series0.error_rate()).isEqualTo(0.5);
        assertThat(series0.p50_ms()).isEqualTo(10.0);
        assertThat(series0.p90_ms()).isEqualTo(20.0);
        assertThat(series0.p99_ms()).isEqualTo(20.0);

        ServiceMetricsAggregator.BucketMetric others0 = result.others_series().get(0);
        assertThat(others0.requests()).isEqualTo(2);
        assertThat(others0.error_count()).isEqualTo(1);
        assertThat(others0.error_rate()).isEqualTo(0.5);
        assertThat(others0.p50_ms()).isEqualTo(5.0);
        assertThat(others0.p90_ms()).isEqualTo(7.0);
        assertThat(others0.p99_ms()).isEqualTo(7.0);

        ServiceMetricsAggregator.Result absent =
                ServiceMetricsAggregator.aggregate(List.of(t), "no-such-service", START, END, 60, 15);
        assertThat(absent.series()).allSatisfy(bucket -> {
            assertThat(bucket.requests()).isZero();
            assertThat(bucket.error_count()).isZero();
            assertThat(bucket.error_rate()).isNull();
            assertThat(bucket.p50_ms()).isNull();
        });
        assertThat(absent.others_series().get(0).requests()).isEqualTo(4);
    }

    @Test
    @DisplayName("dependencies 与 T-P1 的边同源，按 calls 降序、同 calls 按服务名升序")
    void dependenciesMatchServiceMapEdges() {
        TraceWindowStore.WindowTrace t1 = trace("t1",
                span("g1", null, "mall-gateway", "2026-12-17T12:00:10Z", 10_000L, Map.of()),
                span("p1", "g1", "mall-portal", "2026-12-17T12:00:11Z", 20_000L, Map.of()),
                span("a1", "g1", "mall-admin", "2026-12-17T12:00:12Z", 30_000L, Map.of()));
        TraceWindowStore.WindowTrace t2 = trace("t2",
                span("g2", null, "mall-gateway", "2026-12-17T12:01:10Z", 10_000L, Map.of()),
                span("p2", "g2", "mall-portal", "2026-12-17T12:01:11Z", 40_000L, Map.of("error", "true")),
                span("a2", "g2", "mall-admin", "2026-12-17T12:01:12Z", 50_000L, Map.of()));
        List<TraceWindowStore.WindowTrace> fixture = List.of(t1, t2);

        ServiceMetricsAggregator.Result result =
                ServiceMetricsAggregator.aggregate(fixture, "mall-gateway", START, END, 60, 15);

        // 与 T-P1 的边同源：过滤 source=目标服务后逐字段一致
        ServiceMapAggregator.Result topology = ServiceMapAggregator.aggregate(fixture, 2000, false);
        List<ServiceMapAggregator.EdgeMetric> expected = new ArrayList<>();
        for (ServiceMapAggregator.EdgeMetric edge : topology.edges()) {
            if (edge.source().equals("mall-gateway")) {
                expected.add(edge);
            }
        }
        expected.sort((left, right) -> {
            int byCalls = Long.compare(right.calls(), left.calls());
            return byCalls != 0 ? byCalls : left.target().compareTo(right.target());
        });
        assertThat(result.dependencies()).hasSize(expected.size());
        for (int i = 0; i < expected.size(); i++) {
            ServiceMapAggregator.EdgeMetric edge = expected.get(i);
            ServiceMetricsAggregator.DependencyMetric dependency = result.dependencies().get(i);
            assertThat(dependency.service()).isEqualTo(edge.target());
            assertThat(dependency.calls()).isEqualTo(edge.calls());
            assertThat(dependency.error_count()).isEqualTo(edge.error_count());
            assertThat(dependency.error_rate()).isEqualTo(edge.error_rate());
            assertThat(dependency.p50_ms()).isEqualTo(edge.p50_ms());
            assertThat(dependency.p95_ms()).isEqualTo(edge.p95_ms());
        }

        // calls 都是 2：同 calls 按服务名升序 => mall-admin 在 mall-portal 前
        assertThat(result.dependencies()).extracting(ServiceMetricsAggregator.DependencyMetric::service)
                .containsExactly("mall-admin", "mall-portal");
        ServiceMetricsAggregator.DependencyMetric portal = result.dependencies().get(1);
        assertThat(portal.calls()).isEqualTo(2);
        assertThat(portal.error_count()).isEqualTo(1);
        assertThat(portal.error_rate()).isEqualTo(0.5);
        assertThat(portal.p50_ms()).isEqualTo(20.0);
        assertThat(portal.p95_ms()).isEqualTo(40.0);

        ServiceMetricsAggregator.Result noDeps =
                ServiceMetricsAggregator.aggregate(fixture, "mall-portal", START, END, 60, 15);
        assertThat(noDeps.dependencies()).isEmpty();
    }

    @Test
    @DisplayName("重复 trace/span 去重；非法 start_at 跳过并记 warning；缺父 span warning 透传")
    void dedupeInvalidStartAtAndWarnings() {
        TraceWindowStore.WindowTrace dupA = trace("dup-1",
                span("s1", null, "mall-portal", "2026-12-17T12:00:05Z", 1_000L, Map.of()));
        TraceWindowStore.WindowTrace dupB = trace("dup-1",
                span("s1", null, "mall-portal", "2026-12-17T12:00:05Z", 1_000L, Map.of()),
                span("s2", null, "mall-portal", null, 1_000L, Map.of()),
                span("s3", null, "mall-portal", "not-a-time", 1_000L, Map.of()),
                span("s4", null, "mall-portal", "2026-12-17T20:00:06+08:00", 2_000L, Map.of()),
                span("s5", "missing-parent", "mall-portal", "2026-12-17T12:00:07Z", 3_000L, Map.of()));

        ServiceMetricsAggregator.Result result =
                ServiceMetricsAggregator.aggregate(List.of(dupA, dupB), "mall-portal", START, END, 60, 15);

        assertThat(result.traces_scanned()).isEqualTo(1);
        assertThat(result.series().get(0).requests()).isEqualTo(3);
        assertThat(result.series().get(0).p50_ms()).isEqualTo(2.0);
        assertThat(result.warnings()).containsExactly("SPAN_START_INVALID", "PARENT_SPAN_MISSING");
    }
}
