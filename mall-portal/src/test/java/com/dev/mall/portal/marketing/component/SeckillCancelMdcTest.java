package com.dev.mall.portal.marketing.component;

import com.dev.mall.portal.marketing.service.SeckillTradeService;

import com.dev.mall.portal.marketing.component.SeckillCancelMessage;

import com.dev.mall.portal.ops.component.MessageAttemptRecorder;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.MDC;
import org.springframework.amqp.core.AmqpTemplate;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * L1e：秒杀取消消息收发两端的业务身份键 MDC（同 CancelOrderSender/Receiver 的口径）。
 * 在桩调用那一刻采样 MDC（业务执行中日志会带的键），方法返回后必须恢复。
 */
@DisplayName("L1e 秒杀取消消息 MDC")
class SeckillCancelMdcTest {

    @AfterEach
    void cleanMdc() {
        MDC.clear();
    }

    @Test
    void senderBindsOrderAndMessageDuringSendAndClearsAfterwards() throws Exception {
        AmqpTemplate amqp = mock(AmqpTemplate.class);
        MessageAttemptRecorder recorder = mock(MessageAttemptRecorder.class);
        when(recorder.newMessageId()).thenReturn("smid-1");
        when(recorder.newPublishAttemptId()).thenReturn("spub-1");
        AtomicReference<String> orderAtSend = new AtomicReference<>();
        AtomicReference<String> messageAtSend = new AtomicReference<>();
        try {
            Mockito.doAnswer(invocation -> {
                orderAtSend.set(MDC.get("order_id"));
                messageAtSend.set(MDC.get("message_id"));
                return null;
            }).when(amqp).send(anyString(), anyString(), any(Message.class));

            SeckillCancelSender sender = new SeckillCancelSender();
            ReflectionTestUtils.setField(sender, "amqpTemplate", amqp);
            ReflectionTestUtils.setField(sender, "objectMapper", new ObjectMapper());
            ReflectionTestUtils.setField(sender, "messageAttemptRecorder", recorder);

            SeckillCancelMessage payload = new SeckillCancelMessage();
            payload.setOrderId(7701L);
            sender.sendDelayCancel(payload, 60000L);
        } finally {
            MDC.clear();
        }

        assertThat(orderAtSend.get()).isEqualTo("7701");
        assertThat(messageAtSend.get()).isEqualTo("smid-1");
        assertThat(MDC.get("order_id")).isNull();
        assertThat(MDC.get("message_id")).isNull();
    }

    @Test
    void receiverBindsDuringBusinessCallAndClearsAfterwards() {
        MessageAttemptRecorder recorder = mock(MessageAttemptRecorder.class);
        when(recorder.newDeliveryAttemptId()).thenReturn("sdel-1");
        AtomicReference<String> orderAtBusiness = new AtomicReference<>();
        AtomicReference<String> attemptAtBusiness = new AtomicReference<>();
        try {
            SeckillTradeService trade = mock(SeckillTradeService.class);
            Mockito.doAnswer(invocation -> {
                orderAtBusiness.set(MDC.get("order_id"));
                attemptAtBusiness.set(MDC.get("delivery_attempt_id"));
                return true;
            }).when(trade).handleTimeoutCancel(any());

            SeckillCancelReceiver receiver = new SeckillCancelReceiver();
            ReflectionTestUtils.setField(receiver, "tradeService", trade);
            ReflectionTestUtils.setField(receiver, "messageAttemptRecorder", recorder);
            ReflectionTestUtils.setField(receiver, "objectMapper", new ObjectMapper());

            MessageProperties properties = new MessageProperties();
            properties.setMessageId("smid-9");
            properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            byte[] body = new ObjectMapper().writeValueAsBytes(newPayload(7702L));
            Message message = new Message(body, properties);
            receiver.handle(body, message);
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            MDC.clear();
        }

        assertThat(orderAtBusiness.get()).isEqualTo("7702");
        assertThat(attemptAtBusiness.get()).isEqualTo("sdel-1");
        assertThat(MDC.get("order_id")).isNull();
        assertThat(MDC.get("delivery_attempt_id")).isNull();
    }

    private static SeckillCancelMessage newPayload(long orderId) {
        SeckillCancelMessage payload = new SeckillCancelMessage();
        payload.setOrderId(orderId);
        payload.setOrderSn("S-1026-" + orderId);
        return payload;
    }
}
