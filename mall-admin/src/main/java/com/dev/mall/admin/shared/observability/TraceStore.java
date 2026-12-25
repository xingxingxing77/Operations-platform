package com.dev.mall.admin.shared.observability;

import java.util.List;
import java.util.Map;

/**
 * 链路存储只读适配（L1c）：admin 只经过本接口查 span，⛔ 浏览器直连 Zipkin。
 *
 * <p>失败必须分档返回，不能折成"这条 trace 没有 span"：
 * 未配置 / 版本或 ID 非法 / 存储不可用 / 已过期未命中，四者语义不同。
 */
@FunctionalInterface
public interface TraceStore {

    enum Status {
        /** 拿到了 span 列表（列表可能为空：trace 存在但没有上报 span，仍是 OK）。 */
        OK,
        NOT_FOUND,
        NOT_CONFIGURED,
        INVALID,
        UNAVAILABLE
    }

    /**
     * 单个 span 的脱敏视图。字段名保持 snake_case：与 `/ops/observability` 其余读口的 JSON 形状一致。
     * `tags` 已按敏感键剔除/截断，只用于展示，不承载业务判定。
     */
    record SpanView(
            String span_id,
            String parent_span_id,
            String service,
            String operation,
            String start_at,
            long duration_us,
            String kind,
            Map<String, String> tags) {
    }

    record TraceFetch(Status status, List<SpanView> spans, boolean truncated, String errorCode) {

        public static TraceFetch ok(List<SpanView> spans, boolean truncated) {
            return new TraceFetch(Status.OK, List.copyOf(spans), truncated, null);
        }

        public static TraceFetch failure(Status status, String errorCode) {
            return new TraceFetch(status, List.of(), false, errorCode);
        }

        public boolean ok() {
            return status == Status.OK;
        }
    }

    TraceFetch fetch(String traceId);
}
