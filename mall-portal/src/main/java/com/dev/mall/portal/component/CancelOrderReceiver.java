package com.dev.mall.portal.component;

import com.dev.mall.common.log.OpsLogMdc;
import com.dev.mall.portal.service.OmsPortalOrderService;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitHandler;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.converter.SimpleMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 取消订单消息的处理者。
 *
 * <p>L1d：每次投递写一串尝试证据 —— {@code delivery_start}（业务执行前，独立事务）、
 * {@code business_commit}/{@code business_rollback}（处理结果）、{@code ack_sent}。
 * 业务异常照旧抛出交给容器重试（重试/死信由容器策略负责，见 {@code RabbitMqConfig}）。
 *
 * <p>只收 {@code Message}、自己用 {@link SimpleMessageConverter} 还原裸 Long：
 * 一是与老队列在途的 Java 序列化体保持同一形制，二是监听器参数表里混用"payload + Message"
 * 依赖容器适配器的参数解析细节，单参数更稳。
 */
@Component
@RabbitListener(queues = "mall.order.cancel")
public class CancelOrderReceiver {
    private static Logger LOGGER =LoggerFactory.getLogger(CancelOrderReceiver.class);
    private static final String EVENT_TYPE = "order.cancel.delay";

    @Autowired
    private OmsPortalOrderService portalOrderService;
    @Autowired
    private MessageAttemptRecorder messageAttemptRecorder;
    @Autowired(required = false)
    private TraceLinkRecorder traceLinkRecorder;
    @Autowired(required = false)
    private Tracer tracer;

    @RabbitHandler
    public void handle(Message message){
        // 消费端新 trace：不把生产端可能几小时的等待拉进同一条 span；关系另写 ops_trace_link。
        Span consumerSpan = startConsumerSpan(message);
        Tracer.SpanInScope scope = tracer != null && consumerSpan != null ? tracer.withSpan(consumerSpan) : null;
        OpsLogMdc.Scope logMdc = null;
        try {
            Long orderId;
            try {
                Object payload = new SimpleMessageConverter().fromMessage(message);
                if (!(payload instanceof Long)) {
                    throw new IllegalStateException("unexpected-payload:" + (payload == null
                            ? "null" : payload.getClass().getSimpleName()));
                }
                orderId = (Long) payload;
            } catch (RuntimeException e) {
                if (consumerSpan != null) {
                    consumerSpan.error(e);
                }
                messageAttemptRecorder.record(MessageAttemptRecorder.Attempt
                        .of(EVENT_TYPE, MessageAttemptRecorder.STAGE_BUSINESS_ROLLBACK,
                                MessageAttemptRecorder.SOURCE_CONSUMER)
                        .withMessage(message.getMessageProperties().getMessageId(), null, null)
                        .withTrace(traceIdOf())
                        .withDelivery(messageAttemptRecorder.newDeliveryAttemptId(),
                                message.getMessageProperties().getRedelivered())
                        .at(message.getMessageProperties().getReceivedExchange(),
                                message.getMessageProperties().getReceivedRoutingKey(),
                                message.getMessageProperties().getConsumerQueue())
                        .state(MessageAttemptRecorder.STATE_FAILED,
                                "payload-conversion-failed:" + e.getClass().getSimpleName())
                        .payload("body_bytes", message.getBody() == null ? 0 : message.getBody().length));
                // 交回容器：转换失败是毒消息，由重试策略/死信队列兜底，⛔ 静默吞掉
                throw e;
            }

            MessageAttemptRecorder.Attempt base = baseAttempt(orderId, message).withTrace(traceIdOf());
            String deliveryAttemptId = messageAttemptRecorder.newDeliveryAttemptId();
            base.withDelivery(deliveryAttemptId, message.getMessageProperties().getRedelivered());
            // L1e：消费期间的业务身份键进 MDC —— 尝试证据、业务取消与 INFO 行由此可按 order_id/message_id 检索；
            // 载荷解析失败的毒消息路径没有订单身份，不绑（那里的证据行本就以 message_id 记账）
            Map<String, String> logFields = new LinkedHashMap<>();
            logFields.put("order_id", String.valueOf(orderId));
            logFields.put("message_id", message.getMessageProperties().getMessageId());
            logFields.put("delivery_attempt_id", deliveryAttemptId);
            logFields.put("event_name", EVENT_TYPE);
            logMdc = OpsLogMdc.bind(logFields);
            if (traceLinkRecorder != null) {
                traceLinkRecorder.linkFromMessage(message, orderId, consumerSpan);
            }
            messageAttemptRecorder.record(copy(base, MessageAttemptRecorder.STAGE_DELIVERY_START)
                    .state(MessageAttemptRecorder.STATE_SUCCEEDED, "listener-invoked"));
            try {
                portalOrderService.cancelOrder(orderId, null);
            } catch (RuntimeException e) {
                if (consumerSpan != null) {
                    consumerSpan.error(e);
                }
                messageAttemptRecorder.record(copy(base, MessageAttemptRecorder.STAGE_BUSINESS_ROLLBACK)
                        .state(MessageAttemptRecorder.STATE_FAILED,
                                "handler-error:" + e.getClass().getSimpleName()));
                throw e;
            }
            messageAttemptRecorder.record(copy(base, MessageAttemptRecorder.STAGE_BUSINESS_COMMIT)
                    .state(MessageAttemptRecorder.STATE_SUCCEEDED, "handler-returned"));
            // auto-ack 模式下"正常返回"只证明容器会 ack；broker 是否持久确认没有观测到
            messageAttemptRecorder.record(copy(base, MessageAttemptRecorder.STAGE_ACK_SENT)
                    .state(MessageAttemptRecorder.STATE_UNKNOWN,
                            "auto-ack:broker-confirm-not-observed"));
            LOGGER.info("process orderId:{}",orderId);
        } finally {
            if (logMdc != null) {
                logMdc.close();
            }
            if (scope != null) {
                scope.close();
            }
            if (consumerSpan != null) {
                consumerSpan.end();
            }
        }
    }

    private Span startConsumerSpan(Message message) {
        if (tracer == null) {
            return null;
        }
        try {
            return tracer.spanBuilder().setNoParent()
                    .name("mq.consume " + EVENT_TYPE)
                    .tag("messaging.system", "rabbitmq")
                    .tag("messaging.destination", String.valueOf(
                            message.getMessageProperties().getConsumerQueue()))
                    .tag("messaging.message_id", String.valueOf(
                            message.getMessageProperties().getMessageId()))
                    .start();
        } catch (RuntimeException e) {
            LOGGER.warn("消费端 span 起不来，继续处理消息（不伪造 trace）: {}", e.toString());
            return null;
        }
    }

    private String traceIdOf() {
        Span span = tracer == null ? null : tracer.currentSpan();
        return span == null || span.context() == null ? null : span.context().traceId();
    }

    /** 基本字段从消息头上取；老消息没有 messageId 时留 NULL（⛔ 用投递序号伪造成 messageId）。 */
    private MessageAttemptRecorder.Attempt baseAttempt(Long orderId, Message message) {
        String messageId = message.getMessageProperties().getMessageId();
        Object businessKey = message.getMessageProperties().getHeaders().get("x-business-key");
        MessageAttemptRecorder.Attempt attempt = MessageAttemptRecorder.Attempt
                .of(EVENT_TYPE, MessageAttemptRecorder.STAGE_DELIVERY_START,
                        MessageAttemptRecorder.SOURCE_CONSUMER)
                .withMessage(messageId,
                        businessKey == null ? "order:" + orderId : String.valueOf(businessKey),
                        orderId)
                .at(message.getMessageProperties().getReceivedExchange(),
                        message.getMessageProperties().getReceivedRoutingKey(),
                        message.getMessageProperties().getConsumerQueue());
        attempt.payload("body_bytes", message.getBody() == null ? 0 : message.getBody().length,
                "body_shape", message.getBody() == null ? "null"
                        : new String(message.getBody(), StandardCharsets.UTF_8).replaceAll("\\s", "")
                        .matches("-?\\d+") ? "long" : "java-serialized-or-other");
        return attempt;
    }

    /** 一条投递尝试的不同阶段共用同一组关联 id；复制一份避免改到已记录的基准对象。 */
    private MessageAttemptRecorder.Attempt copy(MessageAttemptRecorder.Attempt src, String stage) {
        MessageAttemptRecorder.Attempt out = MessageAttemptRecorder.Attempt
                .of(src.eventType, stage, src.source)
                .withMessage(src.messageId, src.businessKey, src.orderId)
                .withDelivery(src.deliveryAttemptId, src.redelivered)
                .at(src.exchangeName, src.routingKey, src.queueName);
        out.payload = src.payload;
        out.traceId = src.traceId;
        return out;
    }
}
