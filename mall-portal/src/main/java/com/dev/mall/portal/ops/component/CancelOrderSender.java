package com.dev.mall.portal.ops.component;

import com.dev.mall.common.log.OpsLogMdc;
import com.dev.mall.common.trace.W3cTraceContext;
import com.dev.mall.portal.shared.constant.QueueEnum;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AmqpTemplate;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 取消订单消息的发出者。
 *
 * <p>L1d：每条消息带稳定的 {@code messageId} 与 {@code x-business-key}，
 * 生产前写 {@code publish_start}、发送返回后写 {@code publish_confirm}。
 * 🔴 本项目未开 publisher confirm ⇒ {@code publish_confirm} 记 state=unknown，
 * 只证明"send 正常返回"，⛔ 不宣称 broker 已确认。
 */
@Component
public class CancelOrderSender {
    private static Logger LOGGER =LoggerFactory.getLogger(CancelOrderSender.class);
    @Autowired
    private AmqpTemplate amqpTemplate;
    @Autowired
    private MessageAttemptRecorder messageAttemptRecorder;
    /** 未启用 tracing 时 Bean 仍在但 currentSpan 是 NOOP；不写编造的 traceparent。 */
    @Autowired(required = false)
    private Tracer tracer;

    public String sendMessage(Long orderId, final long delayTimes){
        String messageId = messageAttemptRecorder.newMessageId();
        String publishAttemptId = messageAttemptRecorder.newPublishAttemptId();
        String businessKey = "order:" + orderId;
        String eventType = "order.cancel.delay";
        String exchange = QueueEnum.QUEUE_TTL_ORDER_CANCEL.getExchange();
        String routingKey = QueueEnum.QUEUE_TTL_ORDER_CANCEL.getRouteKey();
        String traceId = currentTraceId();
        String traceparent = currentTraceparent();
        // L1e：本次投递期间的业务身份键进 MDC —— publish 记录、send 异常与 INFO 行由此可按 order_id/message_id 检索
        Map<String, String> logFields = new LinkedHashMap<>();
        if (orderId != null) {
            logFields.put("order_id", String.valueOf(orderId));
        }
        logFields.put("message_id", messageId);
        logFields.put("event_name", eventType);
        try (OpsLogMdc.Scope ignored = OpsLogMdc.bind(logFields)) {
            messageAttemptRecorder.record(MessageAttemptRecorder.Attempt
                    .of(eventType, MessageAttemptRecorder.STAGE_PUBLISH_START, MessageAttemptRecorder.SOURCE_PRODUCER)
                    .withMessage(messageId, businessKey, orderId)
                    .withTrace(traceId)
                    .withPublish(publishAttemptId)
                    .at(exchange, routingKey, "mall.order.cancel")
                    .state(MessageAttemptRecorder.STATE_UNKNOWN, "publish-started")
                    .payload("delay_ms", delayTimes));
            try {
                //给延迟队列发送消息
                amqpTemplate.convertAndSend(exchange, routingKey, orderId, new MessagePostProcessor() {
                    @Override
                    public Message postProcessMessage(Message message) throws AmqpException {
                        //给消息设置延迟毫秒值
                        message.getMessageProperties().setExpiration(String.valueOf(delayTimes));
                        message.getMessageProperties().setMessageId(messageId);
                        message.getMessageProperties().setHeader("x-business-key", businessKey);
                        message.getMessageProperties().setHeader("x-publish-attempt-id", publishAttemptId);
                        message.getMessageProperties().setHeader("x-correlation-id", businessKey);
                        if (traceparent != null) {
                            message.getMessageProperties().setHeader("traceparent", traceparent);
                        }
                        return message;
                    }
                });
            } catch (RuntimeException e) {
                messageAttemptRecorder.record(MessageAttemptRecorder.Attempt
                        .of(eventType, MessageAttemptRecorder.STAGE_PUBLISH_RETURN, MessageAttemptRecorder.SOURCE_PRODUCER)
                        .withMessage(messageId, businessKey, orderId)
                        .withTrace(traceId)
                        .withPublish(publishAttemptId)
                        .at(exchange, routingKey, "mall.order.cancel")
                        .state(MessageAttemptRecorder.STATE_FAILED, "send-failed:" + e.getClass().getSimpleName()));
                throw e;
            }
            messageAttemptRecorder.record(MessageAttemptRecorder.Attempt
                    .of(eventType, MessageAttemptRecorder.STAGE_PUBLISH_CONFIRM, MessageAttemptRecorder.SOURCE_PRODUCER)
                    .withMessage(messageId, businessKey, orderId)
                    .withTrace(traceId)
                    .withPublish(publishAttemptId)
                    .at(exchange, routingKey, "mall.order.cancel")
                    .state(MessageAttemptRecorder.STATE_UNKNOWN,
                            "send-returned:publisher-confirms-not-enabled"));
            LOGGER.info("send orderId:{}", orderId);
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
