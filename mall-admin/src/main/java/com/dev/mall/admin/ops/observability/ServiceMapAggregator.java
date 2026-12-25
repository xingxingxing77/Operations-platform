package com.dev.mall.admin.ops.observability;

import com.dev.mall.admin.shared.observability.TraceStore;
import com.dev.mall.admin.shared.observability.TraceWindowStore;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 服务级拓扑聚合纯函数（T-P1）：输入按 trace 分组的脱敏 span 视图，输出节点、跨服务边与覆盖统计。
 *
 * <p>口径（首版写死，契约与测试同步）：
 * <ul>
 *   <li>节点只来自实际扫描到的 span 的服务名；服务名空/blank 回退 {@code unknown}，与
 *       {@link com.dev.mall.admin.shared.observability.ZipkinTraceStore} 的 {@code normalize} 一致；⛔ 预设节点、⛔ 补 0。</li>
 *   <li>边只来自同一 trace 内 {@code parent_span_id} 指向的父 span 与当前 span 属于不同服务的父子关系；
 *       同服务父子不产边；缺父 span ⛔ 猜，不产出该边并记 {@code PARENT_SPAN_MISSING} warning。</li>
 *   <li>错误判定：tags 中 {@code error=true}（不区分大小写）或 {@code http.status_code >= 500} 或
 *       {@code status.code=ERROR}（不区分大小写）。</li>
 *   <li>延迟样本 = {@code duration_us / 1000} 毫秒，仅 {@code duration_us > 0} 计入（缺 duration 时
 *       Zipkin 归一为 0，⛔ 拿 0 冒充 0ms 延迟）；最近秩 {@code ceil(p*n)-1}，四舍五入 2 位；无样本为 null。</li>
 *   <li>error_rate 四舍五入 4 位；分母 0 返回 null（⛔ 0）。</li>
 *   <li>节点按 service 升序；边按 source、target 升序；确定性排序便于快照与测试。</li>
 * </ul>
 *
 * <p>本类不依赖 Spring、不读数据库、不写日志；T-P2 的指标时序聚合复用同一套错误判定与分位函数。
 */
public final class ServiceMapAggregator {

    static final String METRIC_BASIS = "span_count";
    static final String WARNING_TRACE_LIMIT_REACHED = "TRACE_LIMIT_REACHED";
    static final String WARNING_PARENT_SPAN_MISSING = "PARENT_SPAN_MISSING";
    private static final String UNKNOWN_SERVICE = "unknown";

    private ServiceMapAggregator() {
    }

    public record NodeMetric(String service, long span_count, long error_count, Double error_rate,
                             Double p50_ms, Double p90_ms, Double p99_ms) {
    }

    public record EdgeMetric(String source, String target, long calls, long error_count, Double error_rate,
                             Double p50_ms, Double p95_ms) {
    }

    public record Coverage(int trace_limit, int traces_scanned, boolean truncated, List<String> services_seen,
                           String metric_basis, List<String> warnings) {
    }

    public record Result(List<NodeMetric> nodes, List<EdgeMetric> edges, Coverage coverage) {
    }

    /**
     * 聚合窗口 trace。相同 traceId 的重复分组按 spanId 合并去重（多服务查询会重复返回同一条 trace）；
     * {@code truncated} 由调用方按上游拉取上限/截断标记传入，这里只如实落到 coverage。
     */
    public static Result aggregate(List<TraceWindowStore.WindowTrace> traces, int traceLimit, boolean truncated) {
        return aggregateMerged(mergeTraces(traces), traceLimit, truncated);
    }

    /**
     * 合并去重 trace/span，供 T-P1/T-P2 共用（同一 trace 被多个服务查询重复返回时只算一次）。
     * 共享 span（同 spanId 不同 service/kind）按 service+kind 区分，⛔ 只按 id 去重。
     */
    public static List<TraceWindowStore.WindowTrace> mergeTraces(List<TraceWindowStore.WindowTrace> traces) {
        List<TraceWindowStore.WindowTrace> input = traces == null ? List.of() : traces;
        Map<String, List<TraceStore.SpanView>> merged = new LinkedHashMap<>();
        Map<String, LinkedHashSet<String>> mergedSpanIds = new LinkedHashMap<>();
        int anonymous = 0;
        for (TraceWindowStore.WindowTrace trace : input) {
            if (trace == null) {
                continue;
            }
            String key = trace.traceId() == null || trace.traceId().isBlank()
                    ? "__anon_" + (anonymous++) : trace.traceId();
            List<TraceStore.SpanView> target = merged.computeIfAbsent(key, k -> new ArrayList<>());
            LinkedHashSet<String> seenIds = mergedSpanIds.computeIfAbsent(key, k -> new LinkedHashSet<>());
            for (TraceStore.SpanView span : trace.spans()) {
                if (span == null) {
                    continue;
                }
                String spanId = span.span_id();
                if (spanId != null && !spanId.isBlank()) {
                    String kind = span.kind() == null ? "" : span.kind();
                    if (!seenIds.add(spanId + "\u0000" + serviceOf(span) + "\u0000" + kind)) {
                        continue;
                    }
                }
                target.add(span);
            }
        }
        List<TraceWindowStore.WindowTrace> out = new ArrayList<>();
        for (Map.Entry<String, List<TraceStore.SpanView>> entry : merged.entrySet()) {
            out.add(new TraceWindowStore.WindowTrace(entry.getKey(), entry.getValue()));
        }
        return out;
    }

    /** 对已合并去重的 trace 聚合节点/边；T-P2 复用同一份边口径。 */
    public static Result aggregateMerged(List<TraceWindowStore.WindowTrace> mergedTraces, int traceLimit, boolean truncated) {
        Map<String, NodeAccumulator> nodes = new TreeMap<>();
        Map<EdgeKey, EdgeAccumulator> edges = new TreeMap<>();
        boolean parentMissing = false;
        for (TraceWindowStore.WindowTrace trace : mergedTraces) {
            List<TraceStore.SpanView> spans = trace.spans();
            Map<String, TraceStore.SpanView> bySpanId = new LinkedHashMap<>();
            for (TraceStore.SpanView span : spans) {
                if (span.span_id() != null && !span.span_id().isBlank()) {
                    bySpanId.putIfAbsent(span.span_id(), span);
                }
            }
            for (TraceStore.SpanView span : spans) {
                String service = serviceOf(span);
                boolean error = isError(span);
                Double durationMs = durationMs(span);
                nodes.computeIfAbsent(service, k -> new NodeAccumulator()).add(error, durationMs);
                String parentId = span.parent_span_id();
                if (parentId == null || parentId.isBlank()) {
                    continue;
                }
                TraceStore.SpanView parent = bySpanId.get(parentId);
                if (parent == null) {
                    parentMissing = true;
                    continue;
                }
                String parentService = serviceOf(parent);
                if (parentService.equals(service)) {
                    continue;
                }
                EdgeKey key = new EdgeKey(parentService, service);
                edges.computeIfAbsent(key, k -> new EdgeAccumulator()).add(error, durationMs);
            }
        }

        List<NodeMetric> nodeMetrics = new ArrayList<>();
        List<String> servicesSeen = new ArrayList<>();
        for (Map.Entry<String, NodeAccumulator> entry : nodes.entrySet()) {
            NodeAccumulator acc = entry.getValue();
            servicesSeen.add(entry.getKey());
            nodeMetrics.add(new NodeMetric(
                    entry.getKey(),
                    acc.count,
                    acc.errors,
                    errorRate(acc.errors, acc.count),
                    percentileMs(acc.durationsMs, 0.50),
                    percentileMs(acc.durationsMs, 0.90),
                    percentileMs(acc.durationsMs, 0.99)));
        }

        List<EdgeMetric> edgeMetrics = new ArrayList<>();
        for (Map.Entry<EdgeKey, EdgeAccumulator> entry : edges.entrySet()) {
            EdgeAccumulator acc = entry.getValue();
            EdgeKey key = entry.getKey();
            edgeMetrics.add(new EdgeMetric(
                    key.source,
                    key.target,
                    acc.calls,
                    acc.errors,
                    errorRate(acc.errors, acc.calls),
                    percentileMs(acc.durationsMs, 0.50),
                    percentileMs(acc.durationsMs, 0.95)));
        }

        LinkedHashSet<String> warningSet = new LinkedHashSet<>();
        if (truncated) {
            warningSet.add(WARNING_TRACE_LIMIT_REACHED);
        }
        if (parentMissing) {
            warningSet.add(WARNING_PARENT_SPAN_MISSING);
        }
        Coverage coverage = new Coverage(
                traceLimit,
                mergedTraces.size(),
                truncated,
                List.copyOf(servicesSeen),
                METRIC_BASIS,
                List.copyOf(warningSet));
        return new Result(List.copyOf(nodeMetrics), List.copyOf(edgeMetrics), coverage);
    }

    /** 错误判定：三个命中方式集中在此，T-P2 复用同一函数。 */
    public static boolean isError(TraceStore.SpanView span) {
        Map<String, String> tags = span.tags();
        if (tags == null || tags.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || value == null) {
                continue;
            }
            String normalizedKey = key.trim().toLowerCase(Locale.ROOT);
            String normalizedValue = value.trim();
            if ("error".equals(normalizedKey) && "true".equalsIgnoreCase(normalizedValue)) {
                return true;
            }
            if ("status.code".equals(normalizedKey) && "ERROR".equalsIgnoreCase(normalizedValue)) {
                return true;
            }
            if ("http.status_code".equals(normalizedKey)) {
                try {
                    if (Integer.parseInt(normalizedValue) >= 500) {
                        return true;
                    }
                } catch (NumberFormatException ignored) {
                    // 非数字状态码不判错误，⛔ 猜
                }
            }
        }
        return false;
    }

    /** 错误率：分母 0 返回 null（⛔ 0）；其余四舍五入 4 位。 */
    public static Double errorRate(long errorCount, long total) {
        if (total <= 0) {
            return null;
        }
        return round(errorCount / (double) total, 4);
    }

    /** 最近秩分位（ceil(p*n)-1）：空样本返回 null；毫秒四舍五入 2 位。 */
    public static Double percentileMs(List<Double> durationsMs, double quantile) {
        if (durationsMs == null || durationsMs.isEmpty()) {
            return null;
        }
        List<Double> sorted = new ArrayList<>(durationsMs);
        Collections.sort(sorted);
        int index = (int) Math.ceil(quantile * sorted.size()) - 1;
        index = Math.max(0, Math.min(index, sorted.size() - 1));
        return round(sorted.get(index), 2);
    }

    public static Double durationMs(TraceStore.SpanView span) {
        return span.duration_us() > 0 ? span.duration_us() / 1000.0 : null;
    }

    private static Double round(double value, int scale) {
        return BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP).doubleValue();
    }

    public static String serviceOf(TraceStore.SpanView span) {
        String service = span.service();
        return service == null || service.isBlank() ? UNKNOWN_SERVICE : service;
    }

    private record EdgeKey(String source, String target) implements Comparable<EdgeKey> {
        @Override
        public int compareTo(EdgeKey other) {
            int bySource = source.compareTo(other.source);
            return bySource != 0 ? bySource : target.compareTo(other.target);
        }
    }

    private static final class NodeAccumulator {
        long count;
        long errors;
        final List<Double> durationsMs = new ArrayList<>();

        public void add(boolean error, Double durationMs) {
            count++;
            if (error) {
                errors++;
            }
            if (durationMs != null) {
                durationsMs.add(durationMs);
            }
        }
    }

    private static final class EdgeAccumulator {
        long calls;
        long errors;
        final List<Double> durationsMs = new ArrayList<>();

        public void add(boolean error, Double durationMs) {
            calls++;
            if (error) {
                errors++;
            }
            if (durationMs != null) {
                durationsMs.add(durationMs);
            }
        }
    }
}
