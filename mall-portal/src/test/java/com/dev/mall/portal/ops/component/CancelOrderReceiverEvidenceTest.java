package com.dev.mall.portal.ops.component;

import com.dev.mall.portal.ops.component.CancelOrderReceiver;
import com.dev.mall.portal.ops.component.MessageAttemptRecorder;

import com.dev.mall.portal.order.service.OmsPortalOrderService;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.utils.SerializationUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * L1d 消费端证据（不启 RabbitMQ）：
 *
 * <ul>
 *   <li>成功：delivery_start → handler-returned → ack_sent(unknown) 三条，且业务方法收到正确 orderId；</li>
 *   <li>业务异常：写 business_rollback(failed) 后**继续抛出**（交容器重试/死信）；</li>
 *   <li>转换失败：写 failed 证据后抛出，⛔ 静默吞掉毒消息。</li>
 * </ul>
 */
@DisplayName("L1d 取消消息消费端：三条尝试证据 + 异常不吞")
class CancelOrderReceiverEvidenceTest {

    private static Message longMessage(long orderId) {
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_SERIALIZED_OBJECT);
        properties.setMessageId("mid-test");
        properties.setHeader("x-business-key", "order:" + orderId);
        properties.setReceivedExchange("mall.order.cancel.ttl.exchange");
        properties.setReceivedRoutingKey("mall.order.cancel");
        properties.setConsumerQueue("mall.order.cancel");
        return new Message(SerializationUtils.serialize(orderId), properties);
    }

    private static Message brokenMessage() {
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_SERIALIZED_OBJECT);
        properties.setMessageId("mid-broken");
        return new Message("not-a-java-serialized-long".getBytes(StandardCharsets.UTF_8), properties);
    }

    private static CancelOrderReceiver receiver(OmsPortalOrderService service,
                                                MessageAttemptRecorder recorder) {
        CancelOrderReceiver receiver = new CancelOrderReceiver();
        ReflectionTestUtils.setField(receiver, "portalOrderService", service);
        ReflectionTestUtils.setField(receiver, "messageAttemptRecorder", recorder);
        return receiver;
    }

    @Test
    void successWritesDeliveryCommitAndHonestAck() {
        OmsPortalOrderService service = mock(OmsPortalOrderService.class);
        MessageAttemptRecorder recorder = mock(MessageAttemptRecorder.class);
        when(recorder.newDeliveryAttemptId()).thenReturn("d1");

        receiver(service, recorder).handle(42L, longMessage(42L));

        verify(service).cancelOrder(42L, null);
        ArgumentCaptor<MessageAttemptRecorder.Attempt> captor =
                ArgumentCaptor.forClass(MessageAttemptRecorder.Attempt.class);
        verify(recorder, org.mockito.Mockito.times(3)).record(captor.capture());
        List<MessageAttemptRecorder.Attempt> attempts = captor.getAllValues();
        assertThat(attempts).extracting(a -> a.stage)
                .containsExactly("delivery_start", "business_commit", "ack_sent");
        assertThat(attempts).extracting(a -> a.state)
                .containsExactly("succeeded", "succeeded", "unknown");
        assertThat(attempts.get(2).reason).contains("broker-confirm-not-observed");
        assertThat(attempts).allSatisfy(a -> assertThat(a.orderId).isEqualTo(42L));
        assertThat(attempts).allSatisfy(a -> assertThat(a.messageId).isEqualTo("mid-test"));
    }

    @Test
    void businessFailureWritesRollbackAndRethrows() {
        OmsPortalOrderService service = mock(OmsPortalOrderService.class);
        MessageAttemptRecorder recorder = mock(MessageAttemptRecorder.class);
        when(recorder.newDeliveryAttemptId()).thenReturn("d2");
        doThrow(new IllegalStateException("boom")).when(service).cancelOrder(42L, null);

        assertThatThrownBy(() -> receiver(service, recorder).handle(42L, longMessage(42L)))
                .isInstanceOf(IllegalStateException.class);

        ArgumentCaptor<MessageAttemptRecorder.Attempt> captor =
                ArgumentCaptor.forClass(MessageAttemptRecorder.Attempt.class);
        verify(recorder, org.mockito.Mockito.times(2)).record(captor.capture());
        assertThat(captor.getAllValues()).extracting(a -> a.stage)
                .containsExactly("delivery_start", "business_rollback");
        assertThat(captor.getAllValues().get(1).state).isEqualTo("failed");
    }

    @Test
    void conversionFailureIsEvidenceThenRethrown() {
        OmsPortalOrderService service = mock(OmsPortalOrderService.class);
        MessageAttemptRecorder recorder = mock(MessageAttemptRecorder.class);
        when(recorder.newDeliveryAttemptId()).thenReturn("d3");

        assertThatThrownBy(() -> receiver(service, recorder).handle((Long) null, brokenMessage()))
                .isInstanceOf(RuntimeException.class);

        ArgumentCaptor<MessageAttemptRecorder.Attempt> captor =
                ArgumentCaptor.forClass(MessageAttemptRecorder.Attempt.class);
        verify(recorder).record(captor.capture());
        assertThat(captor.getValue().stage).isEqualTo("business_rollback");
        assertThat(captor.getValue().state).isEqualTo("failed");
        assertThat(captor.getValue().reason).startsWith("payload-conversion-failed");
        verify(service, org.mockito.Mockito.never()).cancelOrder(any(), any());
    }

    @Test
    void rawBytesPayloadGoesToDeadLetterWithFailedEvidence() {
        OmsPortalOrderService service = mock(OmsPortalOrderService.class);
        MessageAttemptRecorder recorder = mock(MessageAttemptRecorder.class);
        when(recorder.newDeliveryAttemptId()).thenReturn("d-bytes");

        assertThatThrownBy(() -> receiver(service, recorder)
                .handle("not-a-long".getBytes(StandardCharsets.UTF_8), brokenMessage()))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);

        ArgumentCaptor<MessageAttemptRecorder.Attempt> captor =
                ArgumentCaptor.forClass(MessageAttemptRecorder.Attempt.class);
        verify(recorder).record(captor.capture());
        assertThat(captor.getValue().stage).isEqualTo("business_rollback");
        assertThat(captor.getValue().state).isEqualTo("failed");
        assertThat(captor.getValue().reason).isEqualTo("payload-conversion-failed:bytes");
        verify(service, org.mockito.Mockito.never()).cancelOrder(any(), any());
    }

    @Test
    void bindsOrderMessageAndAttemptMdcDuringBusinessCallAndClearsAfterwards() {
        OmsPortalOrderService service = mock(OmsPortalOrderService.class);
        MessageAttemptRecorder recorder = mock(MessageAttemptRecorder.class);
        when(recorder.newDeliveryAttemptId()).thenReturn("d-mdc");
        java.util.concurrent.atomic.AtomicReference<String> orderAtBusiness =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> messageAtBusiness =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> attemptAtBusiness =
                new java.util.concurrent.atomic.AtomicReference<>();
        try {
            org.mockito.Mockito.doAnswer(invocation -> {
                orderAtBusiness.set(org.slf4j.MDC.get("order_id"));
                messageAtBusiness.set(org.slf4j.MDC.get("message_id"));
                attemptAtBusiness.set(org.slf4j.MDC.get("delivery_attempt_id"));
                return null;
            }).when(service).cancelOrder(42L, null);

            receiver(service, recorder).handle(42L, longMessage(42L));
        } finally {
            org.slf4j.MDC.clear();
        }

        // L1e：业务执行期间 MDC 带订单/消息/投递身份键（集中日志索引列由此可查），
        // handle 返回后恢复 —— 监听容器线程的 MDC 不许跨消息泄漏
        assertThat(orderAtBusiness.get()).isEqualTo("42");
        assertThat(messageAtBusiness.get()).isEqualTo("mid-test");
        assertThat(attemptAtBusiness.get()).isEqualTo("d-mdc");
        assertThat(org.slf4j.MDC.get("order_id")).isNull();
        assertThat(org.slf4j.MDC.get("message_id")).isNull();
        assertThat(org.slf4j.MDC.get("delivery_attempt_id")).isNull();
    }

    @Test
    void consumerSpanAndTraceLinkAreWiredAndClosed() {
        OmsPortalOrderService service = mock(OmsPortalOrderService.class);
        MessageAttemptRecorder recorder = mock(MessageAttemptRecorder.class);
        TraceLinkRecorder links = mock(TraceLinkRecorder.class);
        Tracer tracer = mock(Tracer.class);
        Span.Builder builder = mock(Span.Builder.class);
        Span span = mock(Span.class);
        TraceContext context = mock(TraceContext.class);
        Tracer.SpanInScope scope = mock(Tracer.SpanInScope.class);
        when(recorder.newDeliveryAttemptId()).thenReturn("d-link");
        when(tracer.spanBuilder()).thenReturn(builder);
        when(builder.setNoParent()).thenReturn(builder);
        when(builder.name(anyString())).thenReturn(builder);
        when(builder.tag(anyString(), anyString())).thenReturn(builder);
        when(builder.start()).thenReturn(span);
        when(tracer.withSpan(span)).thenReturn(scope);
        when(tracer.currentSpan()).thenReturn(span);
        when(span.context()).thenReturn(context);
        when(context.traceId()).thenReturn("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        when(context.spanId()).thenReturn("bbbbbbbbbbbbbbbb");

        CancelOrderReceiver receiver = receiver(service, recorder);
        ReflectionTestUtils.setField(receiver, "tracer", tracer);
        ReflectionTestUtils.setField(receiver, "traceLinkRecorder", links);

        receiver.handle(42L, longMessage(42L));

        verify(links).linkFromMessage(any(Message.class), eq(42L), same(span));
        verify(scope).close();
        verify(span).end();
        ArgumentCaptor<MessageAttemptRecorder.Attempt> captor =
                ArgumentCaptor.forClass(MessageAttemptRecorder.Attempt.class);
        verify(recorder, org.mockito.Mockito.times(3)).record(captor.capture());
        assertThat(captor.getAllValues()).allSatisfy(attempt ->
                assertThat(attempt.traceId).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"));
    }
}
