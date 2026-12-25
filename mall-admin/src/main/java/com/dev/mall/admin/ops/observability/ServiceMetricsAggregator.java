package com.dev.mall.admin.ops.observability;

import com.dev.mall.admin.shared.observability.TraceStore;
import com.dev.mall.admin.shared.observability.TraceWindowStore;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * 按服务指标时序与依赖的纯聚合函数（T-P2）：零 Spring、零 DB、零 IO。
 *
 * <p>口径（与 T-P1 同一套错误判定/分位/去重/边计算，⛔ 维护第二套阈值）：
 * <ul>
 *   <li>固定桶骨架由调用方传入（windowStart、stepSeconds、bucketCount），桶按 span.start_at 归属，
 *       区间左闭右开 {@code [bucket_start, bucket_start + step)}；窗口外或 start_at 不可解析的 span 不进桶
 *       （后者记 {@code SPAN_START_INVALID} warning）。</li>
 *   <li>{@code series} 只聚合目标服务；{@code others_series} 聚合窗口内除目标服务外的所有服务（排除自身）。</li>
 *   <li>每桶 {@code requests} 为采样 span 数（metric_basis=span_count）；空桶 {@code requests=0/error_count=0}，
 *       {@code error_rate/p50_ms/p90_ms/p99_ms} 全为 null（⛔ 补 0）。</li>
 *   <li>{@code dependencies} 直接取 {@link ServiceMapAggregator} 同一份跨服务边，过滤 source=目标服务，
 *       按 calls 降序、同 calls 按服务名升序。</li>
 *   <li>延迟样本、错误判定、error_rate 与分位函数全部复用 {@link ServiceMapAggregator}。</li>
 * </ul>
 */
public final class ServiceMetricsAggregator {

    static final String WARNING_SPAN_START_INVALID = "SPAN_START_INVALID";

    private ServiceMetricsAggregator() {
    }

    public record BucketMetric(String bucket_start, long requests, long error_count, Double error_rate,
                               Double p50_ms, Double p90_ms, Double p99_ms) {
    }

    public record DependencyMetric(String service, long calls, long error_count, Double error_rate,
                                   Double p50_ms, Double p95_ms) {
    }

    public record Result(List<BucketMetric> series, List<BucketMetric> others_series,
                         List<DependencyMetric> dependencies, int traces_scanned, List<String> warnings) {
    }

    public static Result aggregate(List<TraceWindowStore.WindowTrace> traces, String service,
                                   Instant windowStart, Instant windowEnd,
                                   int stepSeconds, int bucketCount) {
        List<TraceWindowStore.WindowTrace> merged = ServiceMapAggregator.mergeTraces(traces);
        int safeStepSeconds = Math.max(1, stepSeconds);
        long stepMillis = safeStepSeconds * 1000L;
        BucketAccumulator[] targetBuckets = new BucketAccumulator[bucketCount];
        BucketAccumulator[] otherBuckets = new BucketAccumulator[bucketCount];
        for (int i = 0; i < bucketCount; i++) {
            targetBuckets[i] = new BucketAccumulator();
            otherBuckets[i] = new BucketAccumulator();
        }
        boolean spanStartInvalid = false;
        for (TraceWindowStore.WindowTrace trace : merged) {
            for (TraceStore.SpanView span : trace.spans()) {
                if (span == null) {
                    continue;
                }
                Instant start = parseStart(span.start_at());
                if (start == null) {
                    spanStartInvalid = true;
                    continue;
                }
                if (start.isBefore(windowStart) || !start.isBefore(windowEnd)) {
                    continue;
                }
                long offsetMillis = Duration.between(windowStart, start).toMillis();
                int index = (int) (offsetMillis / stepMillis);
                if (index < 0 || index >= bucketCount) {
                    continue;
                }
                boolean error = ServiceMapAggregator.isError(span);
                Double durationMs = ServiceMapAggregator.durationMs(span);
                if (service.equals(ServiceMapAggregator.serviceOf(span))) {
                    targetBuckets[index].add(error, durationMs);
                } else {
                    otherBuckets[index].add(error, durationMs);
                }
            }
        }

        List<BucketMetric> series = new ArrayList<>();
        List<BucketMetric> othersSeries = new ArrayList<>();
        for (int i = 0; i < bucketCount; i++) {
            String bucketStart = windowStart.plusSeconds((long) i * safeStepSeconds).toString();
            series.add(targetBuckets[i].toMetric(bucketStart));
            othersSeries.add(otherBuckets[i].toMetric(bucketStart));
        }

        // dependencies 与 T-P1 的边同源：直接消费 ServiceMapAggregator 的同一份边集合
        ServiceMapAggregator.Result topology = ServiceMapAggregator.aggregateMerged(merged, 1, false);
        List<DependencyMetric> dependencies = new ArrayList<>();
        for (ServiceMapAggregator.EdgeMetric edge : topology.edges()) {
            if (!edge.source().equals(service)) {
                continue;
            }
            dependencies.add(new DependencyMetric(
                    edge.target(), edge.calls(), edge.error_count(), edge.error_rate(),
                    edge.p50_ms(), edge.p95_ms()));
        }
        dependencies.sort((left, right) -> {
            int byCalls = Long.compare(right.calls(), left.calls());
            return byCalls != 0 ? byCalls : left.service().compareTo(right.service());
        });

        List<String> warnings = new ArrayList<>();
        if (spanStartInvalid) {
            warnings.add(WARNING_SPAN_START_INVALID);
        }
        for (String warning : topology.coverage().warnings()) {
            if (!warnings.contains(warning)) {
                warnings.add(warning);
            }
        }
        return new Result(List.copyOf(series), List.copyOf(othersSeries), List.copyOf(dependencies),
                merged.size(), List.copyOf(warnings));
    }

    private static Instant parseStart(String startAt) {
        if (startAt == null || startAt.isBlank()) {
            return null;
        }
        String trimmed = startAt.trim();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            try {
                return OffsetDateTime.parse(trimmed).toInstant();
            } catch (DateTimeParseException ignoredToo) {
                return null;
            }
        }
    }

    private static final class BucketAccumulator {
        long requests;
        long errors;
        final List<Double> durationsMs = new ArrayList<>();

        public void add(boolean error, Double durationMs) {
            requests++;
            if (error) {
                errors++;
            }
            if (durationMs != null) {
                durationsMs.add(durationMs);
            }
        }

        public BucketMetric toMetric(String bucketStart) {
            return new BucketMetric(
                    bucketStart,
                    requests,
                    errors,
                    ServiceMapAggregator.errorRate(errors, requests),
                    ServiceMapAggregator.percentileMs(durationsMs, 0.50),
                    ServiceMapAggregator.percentileMs(durationsMs, 0.90),
                    ServiceMapAggregator.percentileMs(durationsMs, 0.99));
        }
    }
}
