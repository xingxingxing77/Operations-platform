package com.dev.mall.admin.shared.observability;

import java.util.List;
import java.util.Map;

/**
 * 集中日志只读适配（L1e）：admin 经本接口查独立日志索引，⛔ 浏览器直连 ES。
 *
 * <p>失败必须分档：未配置 / 索引不存在 / 无权限 / 存储不可用，四者都不能折成「没有日志」。
 * 返回条目只保留脱敏白名单字段；原始 message 不入索引，查询也不回传。
 */
@FunctionalInterface
public interface LogStore {

    enum Status {
        OK,
        NOT_FOUND,
        NOT_CONFIGURED,
        UNAVAILABLE
    }

    /** 查询条件；`objectRef` 由 controller 从 object_type/object_id 拼成 `type:id`。 */
    record LogQuery(
            String orderId,
            String objectRef,
            String correlationId,
            String runId,
            String traceId,
            String level,
            String service,
            String from,
            String to,
            int limit) {
    }

    record LogFetch(Status status, List<Map<String, Object>> items, long total, String errorCode) {

        public static LogFetch ok(List<Map<String, Object>> items, long total) {
            return new LogFetch(Status.OK, List.copyOf(items), total, null);
        }

        public static LogFetch failure(Status status, String errorCode) {
            return new LogFetch(status, List.of(), 0L, errorCode);
        }

        public boolean ok() {
            return status == Status.OK;
        }
    }

    LogFetch query(LogQuery query);
}
