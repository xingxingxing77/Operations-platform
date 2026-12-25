package com.dev.mall.portal.ops.component;

import com.dev.mall.common.log.OpsLogMdc;
import com.dev.mall.portal.order.service.OmsPortalOrderService;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitHandler;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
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
 * <p>收「转换后的 Long 载荷 + 原始 Message」双参（2026-10-26 修正：单参 Message 的旧签名
 * 匹配不上容器按载荷类型找监听方法的规则 ⇒ NoSuchMethodException，消费端从未真正跑过；
 * 真机现证订单是定时任务关的、消费证据与 ops_trace_link 关系行全缺）。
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

    /**
     * 原始字节载荷（缺 __TypeId__ / 非 JSON 数字）：容器无法转成 Long。
     * 🔴 2026-10-26 真机现证：只声明 Long 处理器时容器抛 NoSuchMethod 并**停掉消费者**，
     * 消息留在队列、无证据、无死信。这里记 failed 证据后显式拒绝不重回队列 ⇒ 走 DLX 死信。
     */
    @RabbitHandler
    public void handle(byte[] body, Message message) {
        String messageId = message.getMessageProperties().getMessageId();
        messageAttemptRecorder.record(MessageAttemptRecorder.Attempt
                .of(EVENT_TYPE, MessageAttemptRecorder.STAGE_BUSINESS_ROLLBACK,
                        MessageAttemptRecorder.SOURCE_CONSUMER)
                .withMessage(messageId, null, null)
                .withTrace(traceIdOf())
                .withDelivery(messageAttemptRecorder.newDeliveryAttemptId(),
                        message.getMessageProperties().getRedelivered())
                .at(message.getMessageProperties().getReceivedExchange(),
                        message.getMessageProperties().getReceivedRoutingKey(),
                        message.getMessageProperties().getConsumerQueue())
                .state(MessageAttemptRecorder.STATE_FAILED, "payload-conversion-failed:bytes")
                .payload("body_bytes", body == null ? 0 : body.length));
        throw new AmqpRejectAndDontRequeueException("unexpected-payload:bytes");
    }

    @RabbitHandler
    public void handle(Long orderId, Message message){
        // 签名修正（2026-10-26 真机现证）：容器先把消息体转成 Long 再找监听方法，
        // 原来的单参 Message 签名匹配不上 ⇒ NoSuchMethodException、消费端从未真正跑过
        // （订单是定时任务关的，消费证据/关系行全缺）。双参形态 = 转换后载荷 + 原始 Message。
        Span consumerSpan = startConsumerSpan(message);
        Tracer.SpanInScope scope = tracer != null && consumerSpan != null ? tracer.withSpan(consumerSpan) : null;
        OpsLogMdc.Scope logMdc = null;
        try {
            if (orderId == null) {
                // 载荷为 null 属毒消息：记一条 failed 证据后交回容器（重试/死信兜底），⛔ 静默吞掉
                if (consumerSpan != null) {
                    consumerSpan.error(new IllegalStateException("unexpected-payload:null"));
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
                        .state(MessageAttemptRecorder.STATE_FAILED, "payload-conversion-failed:null")
                        .payload("body_bytes", message.getBody() == null ? 0 : message.getBody().length));
                throw new IllegalStateException("unexpected-payload:null");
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
