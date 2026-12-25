package com.dev.mall.admin.shared.observability;

import com.alibaba.fastjson.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 后台侧业务阶段事实（L1b）写入入口：{@code ops_trade_fact}。
 *
 * <p>与 portal 的同名组件是同一张表的两个写入进程（admin 负责发货这类后台动作）。
 * 形状与口径逐字一致：与调用方事务同提交、只增不改、重复键按幂等吞掉、
 * 未知时刻留 NULL。改其中一份时必须同步另一份与建表注释。
 *
 * <p>开关 {@code mall.trade-fact.enabled} 默认 false。
 */
@Component
public class TradeFactRecorder {

    private static final Logger LOGGER = LoggerFactory.getLogger(TradeFactRecorder.class);

    public static final String SCHEMA_VERSION = "v1";
    public static final String FLOW_NORMAL = "normal";
    public static final String STATE_SUCCEEDED = "succeeded";
    public static final String SOURCE_ADMIN_SHIP = "admin-ship";

    private static final String INSERT_SQL =
            "INSERT INTO ops_trade_fact (fact_key, stage_code, stage_version, flow_kind, object_type,"
                    + " object_id, order_id, order_sn, correlation_id, run_id, state, occurred_at,"
                    + " observed_at, committed_at, source_clock, source, source_event_id, trace_id,"
                    + " schema_version, payload_redacted)"
                    + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    private final JdbcTemplate jdbc;
    private final boolean enabled;

    public TradeFactRecorder(DataSource dataSource,
                             @Value("${mall.trade-fact.enabled:false}") boolean enabled) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void recordOrderStage(String stageCode, Long orderId, String orderSn,
                                 String correlationId, String state, Date occurredAt,
                                 String source, Map<String, Object> payload) {
        if (!enabled) {
            return;
        }
        String sourceEventId = "order:" + orderId;
        String factKey = String.join(":", stageCode, "order", String.valueOf(orderId), sourceEventId);
        try {
            jdbc.update(INSERT_SQL,
                    truncate(factKey, 191),
                    truncate(stageCode, 48),
                    "v1",
                    FLOW_NORMAL,
                    "order",
                    String.valueOf(orderId),
                    orderId,
                    truncate(orderSn, 64),
                    truncate(correlationId, 64),
                    null,
                    truncate(state, 16),
                    occurredAt == null ? null : new Timestamp(occurredAt.getTime()),
                    new Timestamp(System.currentTimeMillis()),
                    null,
                    "db",
                    truncate(source, 32),
                    sourceEventId,
                    null,
                    SCHEMA_VERSION,
                    payload == null ? null : JSON.toJSONString(payload));
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            LOGGER.debug("阶段事实重复写入已忽略 fact_key={}", factKey);
        }
    }

    public static Map<String, Object> payload(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return out;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
