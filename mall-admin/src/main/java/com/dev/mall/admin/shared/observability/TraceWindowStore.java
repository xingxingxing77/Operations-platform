package com.dev.mall.admin.shared.observability;

import java.util.List;

/**
 * 链路存储的窗口读能力（T-P1）：服务列表 + 按服务拉取时间窗 trace。
 *
 * <p>单独成接口而不往 {@link TraceStore} 加方法：{@code TraceStore} 是函数式接口，既有单测与替身只实现
 * {@code fetch(traceId)}；窗口能力缺失时服务层按「未配置」分档，⛔ 把「没有窗口读能力」伪装成「窗口内没有调用」。
 *
 * <p>失败分档与 {@link TraceStore} 同口径：未配置 / 超时 / HTTP 非 200 / 坏响应 / 不可用，
 * 返回的 span 复用 {@link TraceStore.SpanView} 的脱敏归一（敏感 tag 剔除、URL 去查询串）。
 */
public interface TraceWindowStore {

    /** 服务列表：Zipkin {@code /api/v2/services} 的 JSON 字符串数组。 */
    record ServiceList(TraceStore.Status status, List<String> services, String errorCode) {

        public static ServiceList ok(List<String> services) {
            return new ServiceList(TraceStore.Status.OK, List.copyOf(services), null);
        }

        public static ServiceList failure(TraceStore.Status status, String errorCode) {
            return new ServiceList(status, List.of(), errorCode);
        }

        public boolean ok() {
            return status == TraceStore.Status.OK;
        }
    }

    /** 一条 trace 的全部 span（按 traceId 分组，供聚合器在同 trace 内解析 parentId）。 */
    record WindowTrace(String traceId, List<TraceStore.SpanView> spans) {
        public WindowTrace {
            spans = spans == null ? List.of() : List.copyOf(spans);
        }
    }

    /** 按服务窗口拉取结果；{@code truncated} 表示返回 trace 数触到 limit 或某条 trace 的 span 超上限。 */
    record TraceWindowFetch(TraceStore.Status status, List<WindowTrace> traces, boolean truncated, String errorCode) {

        public static TraceWindowFetch ok(List<WindowTrace> traces, boolean truncated) {
            return new TraceWindowFetch(TraceStore.Status.OK, List.copyOf(traces), truncated, null);
        }

        public static TraceWindowFetch failure(TraceStore.Status status, String errorCode) {
            return new TraceWindowFetch(status, List.of(), false, errorCode);
        }

        public boolean ok() {
            return status == TraceStore.Status.OK;
        }
    }

    ServiceList services();

    /**
     * 按服务取窗口 trace。{@code endTsMillis}/{@code lookbackMillis} 为毫秒（Zipkin v2 口径），
     * {@code limit} 为本次最多返回的 trace 条数。
     */
    TraceWindowFetch tracesByService(String service, long endTsMillis, long lookbackMillis, int limit);
}
