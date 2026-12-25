package com.dev.mall.portal.ops.component;

import com.dev.mall.common.trace.W3cTraceContext;
import io.micrometer.tracing.Span;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Timestamp;

/**
 * 跨 trace 关联的唯一写入入口：{@code ops_trace_link}。
 *
 * <p>MQ 异步消费不把生产端的等待拉进同一条 trace：消费端起**新 trace**，再用本表把
 * 「生产 trace/span → 消费 trace/span」写成关系行（relation_type=mq_publish_consume）。
 * ⛔ 用时间戳或随机 ID 猜关系；上游头缺失/非法就只留消费 trace，不写关系行。
 *
 * <p>失败只记日志、⛔ 外抛：关系行是旁账，写失败不能把已经处理完的消息变成失败，
 * 也不能让消费端因此重试。开关 {@code mall.trace-link.enabled} 缺省关：DDL 未执行时打开会让每条消费消息都告警（不阻塞业务）。
 */
@Component
public class TraceLinkRecorder {

    private static final Logger LOGGER = LoggerFactory.getLogger(TraceLinkRecorder.class);

    private static final String INSERT_SQL =
            // INSERT IGNORE：唯一键冲突 = no-op，且**不需要 UPDATE 权限**（ops_writer/mall_portal 只有
            // SELECT/INSERT；用 ON DUPLICATE KEY UPDATE id=id 会在重复投递时被 1142 拒掉）。
            "INSERT IGNORE INTO ops_trace_link (source_trace_id, source_span_id, target_trace_id,"
                    + " target_span_id, relation_type, source_event_id, object_type, object_id,"
                    + " order_id, run_id, occurred_at, observed_at, source)"
                    + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)";

    private final JdbcTemplate jdbc;
    private final boolean enabled;

    @Autowired
    public TraceLinkRecorder(DataSource dataSource,
                             @Value("${mall.trace-link.enabled:false}") boolean enabled) {
        this(new JdbcTemplate(dataSource), enabled);
    }

    /** 单测入口：不启 Spring/容器。 */
    TraceLinkRecorder(JdbcTemplate jdbc, boolean enabled) {
        this.jdbc = jdbc;
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 记录一条 MQ 跨 trace 关系。上游头来自消息属性 {@code traceparent}；
     * 没有稳定 messageId 时跳过（唯一键需要它，⛔ 用投递序号伪造）。
     */
    public void linkFromMessage(Message message, Long orderId, Span consumerSpan) {
        if (!enabled || message == null || consumerSpan == null) {
            return;
        }
        W3cTraceContext.TraceIds upstream = W3cTraceContext.parse(
                message.getMessageProperties().getHeaders().get("traceparent"));
        if (upstream == null) {
            return;
        }
        String messageId = message.getMessageProperties().getMessageId();
        if (messageId == null || messageId.isBlank()) {
            return;
        }
        String targetTraceId = consumerSpan.context().traceId();
        String targetSpanId = consumerSpan.context().spanId();
        if (targetTraceId == null || targetTraceId.isBlank()
                || targetSpanId == null || targetSpanId.isBlank()) {
            return;
        }
        Timestamp observedAt = new Timestamp(System.currentTimeMillis());
        java.util.Date published = message.getMessageProperties().getTimestamp();
        Timestamp occurredAt = published == null ? observedAt : new Timestamp(published.getTime());
        try {
            jdbc.update(INSERT_SQL,
                    upstream.traceId(), upstream.spanId(), targetTraceId, targetSpanId,
                    "mq_publish_consume", messageId, "order",
                    orderId == null ? null : String.valueOf(orderId),
                    orderId, null, occurredAt, observedAt, "portal");
        } catch (RuntimeException e) {
            LOGGER.warn("trace link 写入失败（不影响业务） messageId={} 原因={}", messageId, e.toString());
        }
    }
}
