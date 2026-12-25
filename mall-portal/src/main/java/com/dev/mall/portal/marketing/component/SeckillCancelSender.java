package com.dev.mall.portal.marketing.component;

import com.dev.mall.common.log.OpsLogMdc;
import com.dev.mall.common.trace.W3cTraceContext;

import java.util.LinkedHashMap;
import java.util.Map;
import com.dev.mall.portal.ops.component.MessageAttemptRecorder;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import com.dev.mall.portal.shared.constant.QueueEnum;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AmqpTemplate;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 秒杀超时取消消息发送者。
 * 刻意不注册全局 Jackson 转换器：老队列 mall.order.cancel 在途的是 Java 序列化的裸 Long，
 * 全局换掉会在上线瞬间反序列化失败，所以这里自己写 JSON 字节直接 send。
 *
 * <p>L1d：与 {@code CancelOrderSender} 同一条证据口径 —— 生产前 publish_start、返回后 publish_confirm(unknown)。
 */
@Component
public class SeckillCancelSender {
    private static final Logger LOGGER = LoggerFactory.getLogger(SeckillCancelSender.class);

    @Autowired
    private AmqpTemplate amqpTemplate;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private MessageAttemptRecorder messageAttemptRecorder;
    @Autowired(required = false)
    private Tracer tracer;

    public String sendDelayCancel(SeckillCancelMessage payload, long delayMs) throws Exception {
        String messageId = messageAttemptRecorder.newMessageId();
        String publishAttemptId = messageAttemptRecorder.newPublishAttemptId();
        String businessKey = "order:" + payload.getOrderId();
        String eventType = "seckill.cancel.delay";
        String exchange = QueueEnum.QUEUE_TTL_SECKILL_CANCEL.getExchange();
        String routingKey = QueueEnum.QUEUE_TTL_SECKILL_CANCEL.getRouteKey();
        String traceId = currentTraceId();
        String traceparent = currentTraceparent();
        messageAttemptRecorder.record(MessageAttemptRecorder.Attempt
                .of(eventType, MessageAttemptRecorder.STAGE_PUBLISH_START, MessageAttemptRecorder.SOURCE_PRODUCER)
                .withMessage(messageId, businessKey, payload.getOrderId())
                .withTrace(traceId)
                .withPublish(publishAttemptId)
                .at(exchange, routingKey, "mall.seckill.cancel")
                .state(MessageAttemptRecorder.STATE_UNKNOWN, "publish-started")
                .payload("delay_ms", delayMs, "seckill_goods_id", payload.getProductId()));
        // L1e：投递期间的业务身份键进 MDC（同 CancelOrderSender 的口径）
        Map<String, String> logFields = new LinkedHashMap<>();
        logFields.put("order_id", String.valueOf(payload.getOrderId()));
        logFields.put("message_id", messageId);
        logFields.put("event_name", eventType);
        try (OpsLogMdc.Scope ignored = OpsLogMdc.bind(logFields)) {
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setExpiration(String.valueOf(delayMs));
        properties.setMessageId(messageId);
        properties.setHeader("x-business-key", businessKey);
        properties.setHeader("x-publish-attempt-id", publishAttemptId);
        properties.setHeader("x-correlation-id", businessKey);
        if (traceparent != null) {
            properties.setHeader("traceparent", traceparent);
        }
        Message message = new Message(objectMapper.writeValueAsBytes(payload), properties);
        try {
            amqpTemplate.send(exchange, routingKey, message);
        } catch (RuntimeException e) {
            messageAttemptRecorder.record(MessageAttemptRecorder.Attempt
                    .of(eventType, MessageAttemptRecorder.STAGE_PUBLISH_RETURN, MessageAttemptRecorder.SOURCE_PRODUCER)
                    .withMessage(messageId, businessKey, payload.getOrderId())
                    .withTrace(traceId)
                    .withPublish(publishAttemptId)
                    .at(exchange, routingKey, "mall.seckill.cancel")
                    .state(MessageAttemptRecorder.STATE_FAILED, "send-failed:" + e.getClass().getSimpleName()));
            throw e;
        }
        messageAttemptRecorder.record(MessageAttemptRecorder.Attempt
                .of(eventType, MessageAttemptRecorder.STAGE_PUBLISH_CONFIRM, MessageAttemptRecorder.SOURCE_PRODUCER)
                .withMessage(messageId, businessKey, payload.getOrderId())
                .withTrace(traceId)
                .withPublish(publishAttemptId)
                .at(exchange, routingKey, "mall.seckill.cancel")
                .state(MessageAttemptRecorder.STATE_UNKNOWN,
                        "send-returned:publisher-confirms-not-enabled"));
            LOGGER.info("已投递秒杀超时取消 orderId:{} delayMs:{}", payload.getOrderId(), delayMs);
            return messageId;
        }
    }

    private Span currentSpan() {
        return tracer == null ? null : tracer.currentSpan();
    }

    private String currentTraceId() {
        Span span = currentSpan();
        return span == null || span.context() == null ? null : span.context().traceId();
    }

    private String currentTraceparent() {
        Span span = currentSpan();
        if (span == null || span.context() == null) {
            return null;
        }
        return W3cTraceContext.format(span.context().traceId(), span.context().spanId(),
                span.context().sampled());
    }
}
