package com.dev.mall.common.trace;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * W3C Trace Context（{@code traceparent}）的最小解析/生成。
 *
 * <p>只做格式与合法性校验，不依赖 Brave/Micrometer：MQ 两端用它把上游 span 与下游新 trace
 * 写成 {@code ops_trace_link} 的关系行。⛔ 从随机 ID 或时间戳猜链路。
 *
 * <p>规则（W3C Trace Context 1.0）：
 * <ul>
 *   <li>版本两字节；{@code ff} 非法；支持未来版本时允许附加字段；</li>
 *   <li>trace-id 32 位小写十六进制、span-id 16 位小写十六进制；全 0 非法；</li>
 *   <li>flags bit0 = sampled。</li>
 * </ul>
 */
public final class W3cTraceContext {

    private static final Pattern HEADER = Pattern.compile(
            "^([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})(?:-.*)?$");

    private W3cTraceContext() {
    }

    public record TraceIds(String traceId, String spanId, boolean sampled) {
    }

    /** 解析消息头/HTTP 头里的 traceparent；不合法的头返回 null（⛔ 猜一个 ID 继续）。 */
    public static TraceIds parse(Object raw) {
        if (!(raw instanceof String) || ((String) raw).isBlank()) {
            return null;
        }
        Matcher matcher = HEADER.matcher(((String) raw).trim());
        if (!matcher.matches()) {
            return null;
        }
        if ("ff".equals(matcher.group(1))) {
            return null;
        }
        String traceId = matcher.group(2);
        String spanId = matcher.group(3);
        if (allZero(traceId) || allZero(spanId)) {
            return null;
        }
        int flags;
        try {
            flags = Integer.parseInt(matcher.group(4), 16);
        } catch (NumberFormatException e) {
            return null;
        }
        return new TraceIds(traceId, spanId, (flags & 1) == 1);
    }

    /**
     * 生成 traceparent；ID 为空/非十六进制/全 0 时返回 null（⛔ 编一个占位头）。
     * 16 位旧 trace-id 会左补零到 32 位。
     */
    public static String format(String traceId, String spanId, Boolean sampled) {
        String normalizedTrace = normalize(traceId, 32);
        String normalizedSpan = normalize(spanId, 16);
        if (normalizedTrace == null || normalizedSpan == null
                || allZero(normalizedTrace) || allZero(normalizedSpan)) {
            return null;
        }
        return "00-" + normalizedTrace + "-" + normalizedSpan + "-"
                + (Boolean.TRUE.equals(sampled) ? "01" : "00");
    }

    private static String normalize(String value, int length) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String lower = value.trim().toLowerCase();
        if (!lower.matches("[0-9a-f]+") || lower.length() > length) {
            return null;
        }
        return "0".repeat(length - lower.length()) + lower;
    }

    private static boolean allZero(String value) {
        return value.chars().allMatch(ch -> ch == '0');
    }
}
