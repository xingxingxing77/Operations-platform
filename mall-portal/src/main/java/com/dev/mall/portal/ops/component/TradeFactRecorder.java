package com.dev.mall.portal.ops.component;

import com.alibaba.fastjson.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 业务阶段事实（L1b）的唯一写入入口：{@code ops_trade_fact}。
 *
 * <p>三条口径（来自 `plan1/补课线/L1-交易链路监控.md` §4/§7，⛔ 不要改形状）：
 * <ol>
 *   <li><b>与业务事务同事务</b>：本类不开新事务，{@code JdbcTemplate} 加入调用方事务；
 *       事实写不进去就让整笔业务回滚。这与"旁账失败不阻断主流程"（{@code pms_es_sync_fail_log}）
 *       不是一族 —— 那条针对的是无法同事务的外部存储。</li>
 *   <li><b>只增不改</b>：重复键（同一 {@code fact_key}）按幂等重放吞掉，⛔ 不 UPDATE 已发生的事实。</li>
 *   <li><b>未知就是未知</b>：源时钟不可用时 {@code occurred_at} 留 NULL；{@code committed_at} 目前不观测，
 *       一律 NULL（⛔ 用 observed_at 冒充提交时刻）。</li>
 * </ol>
 *
 * <p>开关 {@code mall.trade-fact.enabled} 默认 false：关闭时首行短路，业务行为与引入本组件之前完全一致。
 */
@Component
public class TradeFactRecorder {

    private static final Logger LOGGER = LoggerFactory.getLogger(TradeFactRecorder.class);

    public static final String SCHEMA_VERSION = "v1";
    public static final String FLOW_NORMAL = "normal";
    public static final String FLOW_SECKILL = "seckill";

    public static final String STATE_SUCCEEDED = "succeeded";
    public static final String STATE_FAILED = "failed";
    public static final String STATE_REJECTED = "rejected";
    public static final String STATE_UNKNOWN = "unknown";
    public static final String STATE_NOT_APPLICABLE = "not_applicable";

    /** 写入来源：同一阶段从不同入口进来要能分清（回调、主动查单、MQ、后台、秒杀各自一枚）。 */
    public static final String SOURCE_ORDER_SUBMIT = "order-submit";
    public static final String SOURCE_SECKILL_GRAB = "seckill-grab";
    public static final String SOURCE_MEMBER_CANCEL = "member-cancel";
    public static final String SOURCE_ORDER_TIMEOUT = "order-timeout";
    public static final String SOURCE_CANCEL_MQ = "cancel-mq";
    public static final String SOURCE_SECKILL_CANCEL_MQ = "seckill-cancel-mq";
    public static final String SOURCE_MEMBER_RECEIVE = "member-receive";
    /** R3 自动确认收货：与会员手点区分来源，⛔ 不冒用 member-receive。 */
    public static final String SOURCE_AUTO_CONFIRM = "auto-confirm";
    public static final String SOURCE_AFTER_SALE = "return-apply";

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

    /**
     * 记录一条阶段事实。调用方事务回滚时这条事实一起回滚（这是本类的核心承诺）。
     *
     * @param occurredAt 事实发生时刻；无法从源时钟取得时传 null
     * @param payload    已脱敏的阶段读数（金额、件数、原因码这类）；可为 null
     */
    public void record(String stageCode, String flowKind, String objectType, Object objectId,
                       Long orderId, String orderSn, String correlationId, String state,
                       Date occurredAt, String source, String sourceEventId,
                       Map<String, Object> payload) {
        if (!enabled) {
            return;
        }
        String objectIdText = objectId == null ? null : String.valueOf(objectId);
        String factKey = String.join(":", stageCode, objectType,
                objectIdText == null ? "-" : objectIdText, sourceEventId);
        try {
            jdbc.update(INSERT_SQL,
                    truncate(factKey, 191),
                    truncate(stageCode, 48),
                    "v1",
                    truncate(flowKind, 16),
                    truncate(objectType, 32),
                    truncate(objectIdText, 64),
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
                    truncate(sourceEventId, 191),
                    truncate(MDC.get("traceId"), 64),
                    SCHEMA_VERSION,
                    payload == null ? null : JSON.toJSONString(payload));
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            // 同一事实的重放：已写过就结束。⛔ 不更新旧行（事实只增不改）。
            LOGGER.debug("阶段事实重复写入已忽略 fact_key={}", factKey);
        }
    }

    /** 订单主键阶段：object = 订单，order_id/order_sn 一并落库。 */
    public void recordOrderStage(String stageCode, String flowKind, Long orderId, String orderSn,
                                 String correlationId, String state, Date occurredAt,
                                 String source, Map<String, Object> payload) {
        record(stageCode, flowKind, "order", orderId, orderId, orderSn, correlationId, state,
                occurredAt, source, "order:" + orderId, payload);
    }

    /** 容易读的 payload 构造入口：保持键顺序，便于人工核对与截图。 */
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
