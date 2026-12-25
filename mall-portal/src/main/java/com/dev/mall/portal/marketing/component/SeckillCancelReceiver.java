package com.dev.mall.portal.marketing.component;

import com.dev.mall.portal.marketing.service.SeckillTradeService;

import com.dev.mall.common.log.OpsLogMdc;

import java.util.LinkedHashMap;
import java.util.Map;
import com.dev.mall.portal.ops.component.MessageAttemptRecorder;
import com.dev.mall.portal.ops.component.TraceLinkRecorder;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitHandler;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 秒杀超时取消消费端。
 * 收 byte[] 而不是 Message/POJO：容器默认的 SimpleMessageConverter 会先尝试把 JSON 体
 * 按 Java 序列化反序列化，必然失败并把消息当毒消息丢弃；也不为此注册全局 Jackson 转换器，
 * 否则会打断老队列 mall.order.cancel 在途的裸 Long 消息。解析失败直接记日志丢弃，
 * 业务异常才交给 listener 重试策略。
 *
 * <p>L1d：每次投递写 delivery_start / business_commit（或 business_rollback）/ ack_sent。
 * 解析失败属于"被丢弃"，记 business_rollback(failed, parse-error) 后返回（⛔ 伪造成 commit）。
 */
@Component
@RabbitListener(queues = "mall.seckill.cancel")
public class SeckillCancelReceiver {
    private static final Logger LOGGER = LoggerFactory.getLogger(SeckillCancelReceiver.class);
    private static final String EVENT_TYPE = "seckill.cancel.delay";

    @Autowired
    private SeckillTradeService tradeService;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private MessageAttemptRecorder messageAttemptRecorder;
    @Autowired(required = false)
    private TraceLinkRecorder traceLinkRecorder;
    @Autowired(required = false)
    private Tracer tracer;

    @RabbitHandler
    public void handle(byte[] body, Message message) {
        // 双参形态（2026-10-26 与 CancelOrderReceiver 同因修正）：发送侧 CONTENT_TYPE_JSON
        // 的字节体经 SimpleMessageConverter 转成 byte[] 载荷，单参 Message 签名匹配不上。
        Span consumerSpan = startConsumerSpan(message);
        Tracer.SpanInScope scope = tracer != null && consumerSpan != null ? tracer.withSpan(consumerSpan) : null;
        OpsLogMdc.Scope logMdc = null;
        try {
            String deliveryAttemptId = messageAttemptRecorder.newDeliveryAttemptId();
            SeckillCancelMessage payload;
            try {
                payload = objectMapper.readValue(body, SeckillCancelMessage.class);
            } catch (Exception e) {
                if (consumerSpan != null) {
                    consumerSpan.error(e);
                }
                messageAttemptRecorder.record(copy(baseAttempt(null, message, deliveryAttemptId),
                                MessageAttemptRecorder.STAGE_BUSINESS_ROLLBACK)
                        .state(MessageAttemptRecorder.STATE_FAILED, "parse-error:discarded"));
                LOGGER.error("秒杀取消消息无法解析，丢弃不重投: {}", new String(body, java.nio.charset.StandardCharsets.UTF_8), e);
                return;
            }
            // L1e：消费期间的业务身份键进 MDC（同 CancelOrderReceiver 的口径）
            Map<String, String> logFields = new LinkedHashMap<>();
            logFields.put("order_id", String.valueOf(payload.getOrderId()));
            logFields.put("message_id", message.getMessageProperties().getMessageId());
            logFields.put("delivery_attempt_id", deliveryAttemptId);
            logFields.put("event_name", "seckill.cancel.delay");
            logMdc = OpsLogMdc.bind(logFields);
            MessageAttemptRecorder.Attempt base = baseAttempt(payload.getOrderId(), message, deliveryAttemptId)
                    .withTrace(traceIdOf());
            if (traceLinkRecorder != null) {
                traceLinkRecorder.linkFromMessage(message, payload.getOrderId(), consumerSpan);
            }
            messageAttemptRecorder.record(copy(base, MessageAttemptRecorder.STAGE_DELIVERY_START)
                    .state(MessageAttemptRecorder.STATE_SUCCEEDED, "listener-invoked"));
            boolean processed;
            try {
                processed = tradeService.handleTimeoutCancel(payload);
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
                    .state(MessageAttemptRecorder.STATE_SUCCEEDED,
                            processed ? "handler-returned:applied" : "handler-returned:no-op"));
            messageAttemptRecorder.record(copy(base, MessageAttemptRecorder.STAGE_ACK_SENT)
                    .state(MessageAttemptRecorder.STATE_UNKNOWN,
                            "auto-ack:broker-confirm-not-observed"));
            LOGGER.info("秒杀取消消息处理完成 orderId:{} processed:{}", payload.getOrderId(), processed);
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

    private MessageAttemptRecorder.Attempt baseAttempt(Long orderId, Message message, String deliveryAttemptId) {
        String messageId = message.getMessageProperties().getMessageId();
        Object businessKey = message.getMessageProperties().getHeaders().get("x-business-key");
        return MessageAttemptRecorder.Attempt
                .of(EVENT_TYPE, MessageAttemptRecorder.STAGE_DELIVERY_START,
                        MessageAttemptRecorder.SOURCE_CONSUMER)
                .withMessage(messageId,
                        businessKey == null ? (orderId == null ? null : "order:" + orderId)
                                : String.valueOf(businessKey),
                        orderId)
                .withDelivery(deliveryAttemptId, message.getMessageProperties().getRedelivered())
                .at(message.getMessageProperties().getReceivedExchange(),
                        message.getMessageProperties().getReceivedRoutingKey(),
                        message.getMessageProperties().getConsumerQueue())
                .payload("body_bytes", message.getBody() == null ? 0 : message.getBody().length);
    }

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
