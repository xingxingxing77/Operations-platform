package com.dev.mall.portal.ops.component;

import com.alibaba.fastjson.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * MQ 逐次尝试证据（L1d）的唯一写入入口：{@code ops_message_attempt}。
 *
 * <p>⚠️ 与 {@link TradeFactRecorder} 的事务口径**相反**，这是刻意的：
 * <ul>
 *   <li>事实（业务已经发生的事）必须与业务同事务 —— 业务回滚，事实就不能留；</li>
 *   <li>尝试（"这次处理失败过"本身也是证据）必须用独立短事务 —— 业务回滚时，
 *       {@code delivery_start}/{@code business_rollback} 仍要留下来，否则"失败"这件事会随回滚消失。</li>
 * </ul>
 *
 * <p>三条诚实性约束（04 §I / L1 §7）：
 * <ol>
 *   <li>{@code publish_start} 只证明"准备发送"，不等于已投递；</li>
 *   <li>没有开 publisher confirm 时，{@code publish_confirm} 记 state=unknown 并写明原因，
 *       ⛔ 不把 send() 正常返回标成 broker 已确认；</li>
 *   <li>{@code ack_sent} 只证明"监听器正常返回、容器按 auto-ack 模式会 ack"，
 *       不宣称 broker 已持久确认，原因写进 {@code reason}。</li>
 * </ol>
 *
 * <p>开关沿用 {@code mall.trade-fact.enabled}（与事实同一条证据线，避免两个开关只开一半）。
 */
@Component
public class MessageAttemptRecorder {

    private static final Logger LOGGER = LoggerFactory.getLogger(MessageAttemptRecorder.class);

    public static final String STAGE_PUBLISH_START = "publish_start";
    public static final String STAGE_PUBLISH_CONFIRM = "publish_confirm";
    public static final String STAGE_PUBLISH_RETURN = "publish_return";
    public static final String STAGE_DELIVERY_START = "delivery_start";
    public static final String STAGE_BUSINESS_COMMIT = "business_commit";
    public static final String STAGE_BUSINESS_ROLLBACK = "business_rollback";
    public static final String STAGE_ACK_SENT = "ack_sent";

    public static final String STATE_SUCCEEDED = "succeeded";
    public static final String STATE_FAILED = "failed";
    public static final String STATE_UNKNOWN = "unknown";

    public static final String SOURCE_PRODUCER = "producer";
    public static final String SOURCE_CONSUMER = "consumer";

    private static final String INSERT_SQL =
            "INSERT INTO ops_message_attempt (attempt_id, message_id, business_key, event_type, stage,"
                    + " publish_attempt_id, delivery_attempt_id, parent_attempt_id, queue_name,"
                    + " exchange_name, routing_key, redelivered, order_id, correlation_id, trace_id,"
                    + " state, reason, occurred_at, observed_at, source, payload_redacted)"
                    + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate requiresNew;
    private final boolean enabled;

    public MessageAttemptRecorder(DataSource dataSource, PlatformTransactionManager transactionManager,
                                  @Value("${mall.trade-fact.enabled:false}") boolean enabled) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.requiresNew = new TransactionTemplate(transactionManager);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 一次生产尝试的关联 id（同一条消息的 start/confirm 用它串起来）。 */
    public String newPublishAttemptId() {
        return uuid();
    }

    /** 一次投递尝试的关联 id（消费端每次 listener 调用一枚）。 */
    public String newDeliveryAttemptId() {
        return uuid();
    }

    /** 生产端写入消息头时用的逻辑消息 id。 */
    public String newMessageId() {
        return uuid();
    }

    /**
     * 写一条尝试证据。异常只记日志、⛔ 不外抛 —— 证据写失败不能把已经成功的业务变成失败，
     * 也不能让消费端因为"记账失败"重试一条已经处理完的消息。
     */
    public void record(Attempt attempt) {
        if (!enabled) {
            return;
        }
        long occurredMs = attempt.occurredAt == null ? System.currentTimeMillis() : attempt.occurredAt.getTime();
        String attemptKey = (attempt.messageId == null ? "-" : attempt.messageId)
                + ":" + attempt.attemptKind + ":" + (attempt.attemptId == null ? "-" : attempt.attemptId)
                + ":" + attempt.stage + ":" + occurredMs;
        try {
            requiresNew.executeWithoutResult(status -> jdbc.update(INSERT_SQL,
                    truncate(attemptKey, 191),
                    truncate(attempt.messageId, 64),
                    truncate(attempt.businessKey, 191),
                    truncate(attempt.eventType, 64),
                    truncate(attempt.stage, 32),
                    truncate(attempt.publishAttemptId, 64),
                    truncate(attempt.deliveryAttemptId, 64),
                    truncate(attempt.parentAttemptId, 191),
                    truncate(attempt.queueName, 128),
                    truncate(attempt.exchangeName, 128),
                    truncate(attempt.routingKey, 191),
                    attempt.redelivered,
                    attempt.orderId,
                    truncate(attempt.correlationId, 64),
                    truncate(attempt.traceId, 64),
                    truncate(attempt.state, 16),
                    truncate(attempt.reason, 255),
                    new Timestamp(occurredMs),
                    new Timestamp(System.currentTimeMillis()),
                    truncate(attempt.source, 32),
                    attempt.payload == null ? null : JSON.toJSONString(attempt.payload)));
        } catch (RuntimeException e) {
            LOGGER.warn("消息尝试证据写入失败（不影响业务） stage={} messageId={} 原因={}",
                    attempt.stage, attempt.messageId, e.toString());
        }
    }

    private static String uuid() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 一条尝试证据（可变 POJO 只用于构造，避免十几个位置参数）。 */
    public static class Attempt {
        public String messageId;
        public String businessKey;
        public String eventType;
        public String stage;
        public String attemptKind = "delivery";
        public String attemptId;
        public String publishAttemptId;
        public String deliveryAttemptId;
        public String parentAttemptId;
        public String queueName;
        public String exchangeName;
        public String routingKey;
        public Boolean redelivered;
        public Long orderId;
        public String correlationId;
        public String traceId;
        public String state;
        public String reason;
        public Date occurredAt;
        public String source = SOURCE_CONSUMER;
        public Map<String, Object> payload;

        public static Attempt of(String eventType, String stage, String source) {
            Attempt a = new Attempt();
            a.eventType = eventType;
            a.stage = stage;
            a.source = source;
            a.occurredAt = new Date();
            return a;
        }

        public Attempt withMessage(String messageId, String businessKey, Long orderId) {
            this.messageId = messageId;
            this.businessKey = businessKey;
            this.orderId = orderId;
            return this;
        }

        public Attempt withDelivery(String deliveryAttemptId, Boolean redelivered) {
            this.attemptKind = "delivery";
            this.attemptId = deliveryAttemptId;
            this.deliveryAttemptId = deliveryAttemptId;
            this.redelivered = redelivered;
            return this;
        }

        public Attempt withTrace(String traceId) {
            this.traceId = traceId;
            return this;
        }

        public Attempt withPublish(String publishAttemptId) {
            this.attemptKind = "publish";
            this.attemptId = publishAttemptId;
            this.publishAttemptId = publishAttemptId;
            return this;
        }

        public Attempt at(String exchangeName, String routingKey, String queueName) {
            this.exchangeName = exchangeName;
            this.routingKey = routingKey;
            this.queueName = queueName;
            return this;
        }

        public Attempt state(String state, String reason) {
            this.state = state;
            this.reason = reason;
            return this;
        }

        public Attempt payload(Object... kv) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (int i = 0; i + 1 < kv.length; i += 2) {
                out.put(String.valueOf(kv[i]), kv[i + 1]);
            }
            this.payload = out;
            return this;
        }
    }
}
