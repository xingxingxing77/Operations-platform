package com.dev.mall.admin.ops.observability;

import com.dev.mall.admin.shared.observability.TraceStore;
import com.dev.mall.admin.shared.observability.TraceWindowStore;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * 按服务最近样本链路的摘要纯函数（Z-P4）：输入窗口 trace，输出最近若干条链路摘要。
 *
 * <p>口径（首版写死，契约与测试同步）：
 * <ul>
 *   <li>只保留包含目标服务 span 的 trace（服务名空按 {@code unknown}，与 T-P1 一致）；重复 trace/span 先按
 *       {@link ServiceMapAggregator#mergeTraces} 去重。</li>
 *   <li>入口操作取根 span（无 parent 或 parent 不在本 trace 内）的操作名；多个根按起点升序、同起点按 spanId 升序，
 *       确定性取第一条；操作名去掉 URL 查询串/片段并限长 256 字符。</li>
 *   <li>start_at 取整条 trace 最早 span 起点；duration_us 取最晚 end − 最早 start；任一端读不到为 null，⛔ 补 0。</li>
 *   <li>error 沿用 {@link ServiceMapAggregator#isError}：任一 span 命中即整条链路出错。</li>
 *   <li>最近优先：按 start_at 降序，同起点按 trace_id 升序，起点缺失排最后；limit 在排序后截取。</li>
 * </ul>
 *
 * <p>本类不依赖 Spring、不读数据库、不写日志；输出不含 tags。
 */
public final class ServiceTraceSummarizer {

    static final int MAX_OPERATION_CHARS = 256;

    private ServiceTraceSummarizer() {
    }

    public record TraceSummary(String trace_id, String entry_operation, String start_at,
                               Long duration_us, boolean error, int span_count) {
    }

    public record Result(List<TraceSummary> traces, int traces_scanned, List<String> services_seen) {
    }

    public static Result summarize(List<TraceWindowStore.WindowTrace> traces, String service, int limit) {
        List<TraceWindowStore.WindowTrace> merged = ServiceMapAggregator.mergeTraces(traces);
        List<TraceSummary> summaries = new ArrayList<>();
        Set<String> servicesSeen = new TreeSet<>();
        int scanned = 0;
        for (TraceWindowStore.WindowTrace trace : merged) {
            if (trace == null) {
                continue;
            }
            List<TraceStore.SpanView> spans = trace.spans();
            if (!containsService(spans, service)) {
                continue;
            }
            scanned++;
            boolean error = false;
            Long minMicros = null;
            Long maxMicros = null;
            for (TraceStore.SpanView span : spans) {
                if (span == null) {
                    continue;
                }
                servicesSeen.add(ServiceMapAggregator.serviceOf(span));
                if (ServiceMapAggregator.isError(span)) {
                    error = true;
                }
                Long startMicros = startMicros(span.start_at());
                if (startMicros == null) {
                    continue;
                }
                long endMicros = startMicros + Math.max(0L, span.duration_us());
                if (minMicros == null || startMicros < minMicros) {
                    minMicros = startMicros;
                }
                if (maxMicros == null || endMicros > maxMicros) {
                    maxMicros = endMicros;
                }
            }
            summaries.add(new TraceSummary(
                    trace.traceId(),
                    entryOperation(spans),
                    minMicros == null ? null : Instant.ofEpochSecond(
                            Math.floorDiv(minMicros, 1_000_000L),
                            Math.floorMod(minMicros, 1_000_000L) * 1_000L).toString(),
                    minMicros == null || maxMicros == null || maxMicros < minMicros
                            ? null : maxMicros - minMicros,
                    error,
                    spans.size()));
        }
        summaries.sort((left, right) -> {
            Instant leftStart = parseInstant(left.start_at());
            Instant rightStart = parseInstant(right.start_at());
            if (leftStart != null && rightStart != null) {
                int byStart = rightStart.compareTo(leftStart);
                if (byStart != 0) {
                    return byStart;
                }
            } else if (leftStart != null) {
                return -1;
            } else if (rightStart != null) {
                return 1;
            }
            return String.valueOf(left.trace_id()).compareTo(String.valueOf(right.trace_id()));
        });
        int max = Math.max(0, limit);
        List<TraceSummary> limited = summaries.size() <= max
                ? List.copyOf(summaries) : List.copyOf(summaries.subList(0, max));
        return new Result(limited, scanned, List.copyOf(servicesSeen));
    }

    private static boolean containsService(List<TraceStore.SpanView> spans, String service) {
        if (service == null || service.isBlank()) {
            return false;
        }
        for (TraceStore.SpanView span : spans) {
            if (span != null && service.equals(ServiceMapAggregator.serviceOf(span))) {
                return true;
            }
        }
        return false;
    }

    private static String entryOperation(List<TraceStore.SpanView> spans) {
        Set<String> spanIds = new LinkedHashSet<>();
        for (TraceStore.SpanView span : spans) {
            if (span != null && span.span_id() != null && !span.span_id().isBlank()) {
                spanIds.add(span.span_id());
            }
        }
        List<TraceStore.SpanView> roots = new ArrayList<>();
        for (TraceStore.SpanView span : spans) {
            if (span == null) {
                continue;
            }
            String parentId = span.parent_span_id();
            if (parentId == null || parentId.isBlank() || !spanIds.contains(parentId)) {
                roots.add(span);
            }
        }
        if (roots.isEmpty()) {
            return null;
        }
        roots.sort(Comparator
                .comparing((TraceStore.SpanView span) -> startMicros(span.start_at()),
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(span -> span.span_id() == null ? "" : span.span_id()));
        return sanitizeOperation(roots.get(0).operation());
    }

    private static String sanitizeOperation(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        int cut = text.length();
        int query = text.indexOf('?');
        int fragment = text.indexOf('#');
        if (query >= 0) {
            cut = Math.min(cut, query);
        }
        if (fragment >= 0) {
            cut = Math.min(cut, fragment);
        }
        text = text.substring(0, cut).trim();
        if (text.isEmpty()) {
            return null;
        }
        return text.length() <= MAX_OPERATION_CHARS
                ? text : text.substring(0, MAX_OPERATION_CHARS) + "…";
    }

    private static Long startMicros(String startAt) {
        Instant instant = parseInstant(startAt);
        if (instant == null) {
            return null;
        }
        return instant.getEpochSecond() * 1_000_000L + instant.getNano() / 1_000L;
    }

    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException ignored) {
            try {
                return OffsetDateTime.parse(raw.trim()).toInstant();
            } catch (DateTimeParseException ignoredToo) {
                return null;
            }
        }
    }
}
