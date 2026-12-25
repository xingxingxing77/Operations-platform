package com.dev.mall.admin.ops.observability;

import com.dev.mall.admin.shared.observability.TraceStore;
import com.dev.mall.admin.shared.observability.TraceWindowStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 服务级拓扑聚合纯函数（T-P1）：
 * <ol>
 *   <li>节点指标（span_count/error_count/error_rate/p50/p90/p99）与手算一致；无有效耗时样本 ⇒ 分位 null；</li>
 *   <li>同 trace 跨服务 parentId 边、同服务父子不产边、多 trace 合并、缺父 span 不编边且记 warning；</li>
 *   <li>错误 tag 三种命中方式（error=true / http.status_code>=500 / status.code=ERROR）与大小写；分母 0 ⇒ null；</li>
 *   <li>空 spans ⇒ 空图；截断标记；服务名空回退 unknown；重复 trace/span 去重。</li>
 * </ol>
 *
 * <p>本类不启动容器、不连库、不连 Zipkin。
 */
@DisplayName("T-P1 服务级拓扑聚合器")
class ServiceMapAggregatorTest {

    private static TraceStore.SpanView span(String id, String parentId, String service, long durationUs,
                                           Map<String, String> tags) {
        return new TraceStore.SpanView(id, parentId, service, "op", "2026-12-17T00:00:00Z",
                durationUs, "SERVER", tags);
    }

    private static TraceWindowStore.WindowTrace trace(String traceId, TraceStore.SpanView... spans) {
        return new TraceWindowStore.WindowTrace(traceId, List.of(spans));
    }

    @Test
    @DisplayName("两服务多 trace：节点与跨服务边指标与手算一致")
    void nodesAndEdgesMatchHandCalculatedMetrics() {
        TraceWindowStore.WindowTrace t1 = trace("t1",
                span("gw1", null, "mall-gateway", 10_000L, Map.of()),
                span("gw2", "gw1", "mall-gateway", 20_000L, Map.of()),
                span("po1", "gw1", "mall-portal", 30_000L, Map.of("error", "true")),
                span("po2", "gw1", "mall-portal", 50_000L, Map.of()));
        TraceWindowStore.WindowTrace t2 = trace("t2",
                span("gw3", null, "mall-gateway", 40_000L, Map.of("http.status_code", "503")),
                span("po3", "gw3", "mall-portal", 70_000L, Map.of("status.code", "ERROR")));

        ServiceMapAggregator.Result result =
                ServiceMapAggregator.aggregate(List.of(t1, t2), 100, false);

        assertThat(result.nodes()).hasSize(2);
        ServiceMapAggregator.NodeMetric gateway = result.nodes().get(0);
        assertThat(gateway.service()).isEqualTo("mall-gateway");
        assertThat(gateway.span_count()).isEqualTo(3);
        assertThat(gateway.error_count()).isEqualTo(1);
        assertThat(gateway.error_rate()).isEqualTo(0.3333);
        assertThat(gateway.p50_ms()).isEqualTo(20.0);
        assertThat(gateway.p90_ms()).isEqualTo(40.0);
        assertThat(gateway.p99_ms()).isEqualTo(40.0);

        ServiceMapAggregator.NodeMetric portal = result.nodes().get(1);
        assertThat(portal.service()).isEqualTo("mall-portal");
        assertThat(portal.span_count()).isEqualTo(3);
        assertThat(portal.error_count()).isEqualTo(2);
        assertThat(portal.error_rate()).isEqualTo(0.6667);
        assertThat(portal.p50_ms()).isEqualTo(50.0);
        assertThat(portal.p90_ms()).isEqualTo(70.0);
        assertThat(portal.p99_ms()).isEqualTo(70.0);

        assertThat(result.edges()).hasSize(1);
        ServiceMapAggregator.EdgeMetric edge = result.edges().get(0);
        assertThat(edge.source()).isEqualTo("mall-gateway");
        assertThat(edge.target()).isEqualTo("mall-portal");
        assertThat(edge.calls()).isEqualTo(3);
        assertThat(edge.error_count()).isEqualTo(2);
        assertThat(edge.error_rate()).isEqualTo(0.6667);
        assertThat(edge.p50_ms()).isEqualTo(50.0);
        assertThat(edge.p95_ms()).isEqualTo(70.0);

        ServiceMapAggregator.Coverage coverage = result.coverage();
        assertThat(coverage.trace_limit()).isEqualTo(100);
        assertThat(coverage.traces_scanned()).isEqualTo(2);
        assertThat(coverage.truncated()).isFalse();
        assertThat(coverage.services_seen()).containsExactly("mall-gateway", "mall-portal");
        assertThat(coverage.metric_basis()).isEqualTo("span_count");
        assertThat(coverage.warnings()).isEmpty();
    }

    @Test
    @DisplayName("无有效 duration 样本 ⇒ 分位全为 null（⛔ 用 0 冒充延迟）")
    void noDurationSamplesYieldNullPercentiles() {
        TraceWindowStore.WindowTrace t = trace("t1",
                span("z1", null, "zero-svc", 0L, Map.of()),
                span("m1", null, "mix-svc", 0L, Map.of()),
                span("m2", null, "mix-svc", 2_000L, Map.of()));

        ServiceMapAggregator.Result result = ServiceMapAggregator.aggregate(List.of(t), 10, false);

        ServiceMapAggregator.NodeMetric zero = result.nodes().get(1);
        assertThat(zero.service()).isEqualTo("zero-svc");
        assertThat(zero.span_count()).isEqualTo(1);
        assertThat(zero.error_count()).isZero();
        assertThat(zero.error_rate()).isEqualTo(0.0);
        assertThat(zero.p50_ms()).isNull();
        assertThat(zero.p90_ms()).isNull();
        assertThat(zero.p99_ms()).isNull();

        ServiceMapAggregator.NodeMetric mix = result.nodes().get(0);
        assertThat(mix.service()).isEqualTo("mix-svc");
        assertThat(mix.p50_ms()).isEqualTo(2.0);
        assertThat(mix.p90_ms()).isEqualTo(2.0);
        assertThat(mix.p99_ms()).isEqualTo(2.0);
    }

    @Test
    @DisplayName("跨服务 parentId 边：同服务父子不产边、多 trace 合并、缺父 span 不编边")
    void crossServiceParentEdgesOnly() {
        TraceWindowStore.WindowTrace t1 = trace("t1",
                span("g1", null, "mall-gateway", 10_000L, Map.of()),
                span("p1", "g1", "mall-portal", 20_000L, Map.of()),
                span("p2", "p1", "mall-portal", 30_000L, Map.of()),
                span("p3", "missing-parent", "mall-portal", 40_000L, Map.of()));
        TraceWindowStore.WindowTrace t2 = trace("t2",
                span("g2", null, "mall-gateway", 50_000L, Map.of()),
                span("p4", "g2", "mall-portal", 60_000L, Map.of()));

        ServiceMapAggregator.Result result =
                ServiceMapAggregator.aggregate(List.of(t1, t2), 10, false);

        assertThat(result.edges()).hasSize(1);
        ServiceMapAggregator.EdgeMetric edge = result.edges().get(0);
        assertThat(edge.source()).isEqualTo("mall-gateway");
        assertThat(edge.target()).isEqualTo("mall-portal");
        assertThat(edge.calls()).isEqualTo(2);
        assertThat(edge.p50_ms()).isEqualTo(20.0);
        assertThat(edge.p95_ms()).isEqualTo(60.0);
        assertThat(result.coverage().warnings()).containsExactly("PARENT_SPAN_MISSING");
    }

    @Test
    @DisplayName("重复 traceId 合并、重复 spanId 去重（多服务查询会重复返回同一条 trace）")
    void duplicateTracesAreMergedAndSpansDeduped() {
        TraceWindowStore.WindowTrace fromGateway = trace("dup-1",
                span("g1", null, "mall-gateway", 10_000L, Map.of()));
        TraceWindowStore.WindowTrace fromPortal = trace("dup-1",
                span("g1", null, "mall-gateway", 10_000L, Map.of()),
                span("p1", "g1", "mall-portal", 20_000L, Map.of()));

        ServiceMapAggregator.Result result =
                ServiceMapAggregator.aggregate(List.of(fromGateway, fromPortal), 10, false);

        assertThat(result.coverage().traces_scanned()).isEqualTo(1);
        assertThat(result.nodes()).hasSize(2);
        assertThat(result.nodes().get(0).span_count()).isEqualTo(1);
        assertThat(result.nodes().get(1).span_count()).isEqualTo(1);
        assertThat(result.edges()).hasSize(1);
        assertThat(result.edges().get(0).calls()).isEqualTo(1);
    }

    @Test
    @DisplayName("共享 spanId 跨服务保留（按 service/kind 去重，不丢节点）")
    void sharedSpanIdAcrossServicesIsKept() {
        TraceWindowStore.WindowTrace t = trace("t1",
                span("shared-1", null, "mall-gateway", 10_000L, Map.of()),
                span("shared-1", null, "mall-portal", 20_000L, Map.of()));

        ServiceMapAggregator.Result result = ServiceMapAggregator.aggregate(List.of(t), 10, false);

        assertThat(result.nodes()).hasSize(2);
        assertThat(result.nodes().get(0).span_count()).isEqualTo(1);
        assertThat(result.nodes().get(1).span_count()).isEqualTo(1);
    }

    @Test
    @DisplayName("错误 tag 三种命中方式与大小写；error_rate 分母 0 ⇒ null")
    void errorTagsAndRateDenominator() {
        assertThat(ServiceMapAggregator.isError(span("s", null, "svc", 1000L, Map.of("error", "TRUE")))).isTrue();
        assertThat(ServiceMapAggregator.isError(span("s", null, "svc", 1000L, Map.of("Error", "True")))).isTrue();
        assertThat(ServiceMapAggregator.isError(span("s", null, "svc", 1000L, Map.of("error", "false")))).isFalse();
        assertThat(ServiceMapAggregator.isError(span("s", null, "svc", 1000L, Map.of("http.status_code", "500")))).isTrue();
        assertThat(ServiceMapAggregator.isError(span("s", null, "svc", 1000L, Map.of("http.status_code", "503")))).isTrue();
        assertThat(ServiceMapAggregator.isError(span("s", null, "svc", 1000L, Map.of("http.status_code", "499")))).isFalse();
        assertThat(ServiceMapAggregator.isError(span("s", null, "svc", 1000L, Map.of("http.status_code", "abc")))).isFalse();
        assertThat(ServiceMapAggregator.isError(span("s", null, "svc", 1000L, Map.of("status.code", "ERROR")))).isTrue();
        assertThat(ServiceMapAggregator.isError(span("s", null, "svc", 1000L, Map.of("status.code", "error")))).isTrue();
        assertThat(ServiceMapAggregator.isError(span("s", null, "svc", 1000L, Map.of("status.code", "OK")))).isFalse();
        assertThat(ServiceMapAggregator.isError(span("s", null, "svc", 1000L, Map.of()))).isFalse();

        assertThat(ServiceMapAggregator.errorRate(0, 0)).isNull();
        assertThat(ServiceMapAggregator.errorRate(0, 5)).isEqualTo(0.0);
        assertThat(ServiceMapAggregator.errorRate(1, 3)).isEqualTo(0.3333);
        assertThat(ServiceMapAggregator.errorRate(2, 3)).isEqualTo(0.6667);
    }

    @Test
    @DisplayName("空 spans ⇒ 空图；截断标记写入 warnings；服务名空回退 unknown")
    void emptySpansTruncationAndServiceFallback() {
        ServiceMapAggregator.Result empty = ServiceMapAggregator.aggregate(List.of(), 2000, false);
        assertThat(empty.nodes()).isEmpty();
        assertThat(empty.edges()).isEmpty();
        assertThat(empty.coverage().trace_limit()).isEqualTo(2000);
        assertThat(empty.coverage().traces_scanned()).isZero();
        assertThat(empty.coverage().truncated()).isFalse();
        assertThat(empty.coverage().services_seen()).isEmpty();
        assertThat(empty.coverage().metric_basis()).isEqualTo("span_count");
        assertThat(empty.coverage().warnings()).isEmpty();

        ServiceMapAggregator.Result truncated =
                ServiceMapAggregator.aggregate(List.of(), 10, true);
        assertThat(truncated.coverage().truncated()).isTrue();
        assertThat(truncated.coverage().warnings()).containsExactly("TRACE_LIMIT_REACHED");

        TraceWindowStore.WindowTrace fallback = trace("t1",
                span("n1", null, null, 1_000L, null),
                span("n2", null, "", 2_000L, Map.of()));
        ServiceMapAggregator.Result fallbackResult =
                ServiceMapAggregator.aggregate(List.of(fallback), 10, false);
        assertThat(fallbackResult.nodes()).hasSize(1);
        assertThat(fallbackResult.nodes().get(0).service()).isEqualTo("unknown");
        assertThat(fallbackResult.nodes().get(0).span_count()).isEqualTo(2);
    }

    @Test
    @DisplayName("最近秩分位与四舍五入 2 位")
    void percentileUsesNearestRankAndRoundsTwoDecimals() {
        List<Double> values = List.of(1.234, 2.345, 3.456, 4.567);
        assertThat(ServiceMapAggregator.percentileMs(values, 0.50)).isEqualTo(2.35);
        assertThat(ServiceMapAggregator.percentileMs(values, 0.90)).isEqualTo(4.57);
        assertThat(ServiceMapAggregator.percentileMs(List.of(), 0.50)).isNull();
    }
}
