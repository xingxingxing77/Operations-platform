package com.dev.mall.common.log;

import org.slf4j.MDC;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * L1e 集中日志的业务键 MDC 绑定：order_id / message_id / event_name 等蛇形键，
 * 与 {@code logback-spring.xml} 的 LogStash JSON pattern、{@code document/vector/vector.toml}
 * 的字段白名单同名（单一路径冻结，见 {@code document/vector/README.md}）。
 *
 * <p>trace_id / span_id 由 micrometer-tracing 的 Slf4j MDC 监听按驼峰键 traceId/spanId 自动写入
 * （2026-10-25 真机读数：ops-logs-2026.10.25 共 1710 条，portal 1227 / admin 54 条已带 trace_id）；
 * 业务身份键没有自动机制，由调用处在知道对象身份的那一刻 {@link #bind}，离开作用域自动恢复原值。
 *
 * <p>语义约定：值进入 MDC 即随当条日志入索引，因此只放「这行日志真属于的那个对象」——
 * 交易路径绑被处理的订单/消息，观测读口绑被查询的 order_id / run_id（"这次操作针对该对象"的审计语义）。
 * 空/空串跳过不写：空白键值进索引只是噪声，缺值由查询端按「没读到」口径处理。
 */
public final class OpsLogMdc {

    private OpsLogMdc() {
    }

    /** close() 不抛受检异常，方便在 finally 里直接调。 */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * 把 {@code fields} 里非空键值写入 MDC，返回恢复句柄：close 时把本次写过的键恢复为 bind 前的值
     * （原来没有的删除、原来有的写回），因此支持嵌套 bind。
     */
    public static Scope bind(Map<String, String> fields) {
        Map<String, String> previous = new LinkedHashMap<>();
        if (fields != null) {
            for (Map.Entry<String, String> entry : fields.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (key == null || key.isEmpty() || value == null || value.isEmpty()) {
                    continue;
                }
                previous.put(key, MDC.get(key));
                MDC.put(key, value);
            }
        }
        return () -> {
            for (Map.Entry<String, String> entry : previous.entrySet()) {
                String value = entry.getValue();
                if (value == null) {
                    MDC.remove(entry.getKey());
                } else {
                    MDC.put(entry.getKey(), value);
                }
            }
        };
    }
}
