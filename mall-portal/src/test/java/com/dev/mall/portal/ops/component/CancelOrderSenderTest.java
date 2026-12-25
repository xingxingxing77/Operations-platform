package com.dev.mall.portal.ops.component;

import com.dev.mall.portal.shared.constant.QueueEnum;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.amqp.core.AmqpTemplate;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * L1c 生产端：有当前 span 才写 W3C traceparent，并把 trace_id 带进消息尝试证据；
 * L1e 追加：send 期间业务身份键进 MDC（集中日志的 order_id/message_id 列由此可查）。
 */
@DisplayName("L1c 取消消息生产端 traceparent · L1e 业务键 MDC")
class CancelOrderSenderTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN = "00f067aa0ba902b7";

    @Test
    void writesTraceparentHeaderAndTraceIdOnAttempts() throws Exception {
        AmqpTemplate amqp = mock(AmqpTemplate.class);
        MessageAttemptRecorder recorder = mock(MessageAttemptRecorder.class);
        Tracer tracer = mock(Tracer.class);
        Span span = mock(Span.class);
        TraceContext context = mock(TraceContext.class);
        when(recorder.newMessageId()).thenReturn("mid-1");
        when(recorder.newPublishAttemptId()).thenReturn("pub-1");
        when(tracer.currentSpan()).thenReturn(span);
        when(span.context()).thenReturn(context);
        when(context.traceId()).thenReturn(TRACE);
        when(context.spanId()).thenReturn(SPAN);
        when(context.sampled()).thenReturn(true);

        CancelOrderSender sender = new CancelOrderSender();
        ReflectionTestUtils.setField(sender, "amqpTemplate", amqp);
        ReflectionTestUtils.setField(sender, "messageAttemptRecorder", recorder);
        ReflectionTestUtils.setField(sender, "tracer", tracer);

        sender.sendMessage(42L, 1000L);

        ArgumentCaptor<MessagePostProcessor> processor = ArgumentCaptor.forClass(MessagePostProcessor.class);
        verify(amqp).convertAndSend(eq(QueueEnum.QUEUE_TTL_ORDER_CANCEL.getExchange()),
                eq(QueueEnum.QUEUE_TTL_ORDER_CANCEL.getRouteKey()), eq(42L), processor.capture());
        Message message = new Message(new byte[0], new MessageProperties());
        processor.getValue().postProcessMessage(message);
        assertThat(message.getMessageProperties().getHeaders().get("traceparent"))
                .isEqualTo("00-" + TRACE + "-" + SPAN + "-01");

        ArgumentCaptor<MessageAttemptRecorder.Attempt> attempts =
                ArgumentCaptor.forClass(MessageAttemptRecorder.Attempt.class);
        verify(recorder, times(2)).record(attempts.capture());
        assertThat(attempts.getAllValues()).extracting(a -> a.traceId).containsOnly(TRACE);
        assertThat(attempts.getAllValues()).extracting(a -> a.stage)
                .containsExactly("publish_start", "publish_confirm");
    }

    @Test
    void noCurrentSpanMeansNoTraceparentAndNoFakeTraceId() {
        AmqpTemplate amqp = mock(AmqpTemplate.class);
        MessageAttemptRecorder recorder = mock(MessageAttemptRecorder.class);
        Tracer tracer = mock(Tracer.class);
        when(recorder.newMessageId()).thenReturn("mid-2");
        when(recorder.newPublishAttemptId()).thenReturn("pub-2");
        when(tracer.currentSpan()).thenReturn(null);

        CancelOrderSender sender = new CancelOrderSender();
        ReflectionTestUtils.setField(sender, "amqpTemplate", amqp);
        ReflectionTestUtils.setField(sender, "messageAttemptRecorder", recorder);
        ReflectionTestUtils.setField(sender, "tracer", tracer);

        sender.sendMessage(43L, 1000L);

        ArgumentCaptor<MessagePostProcessor> processor = ArgumentCaptor.forClass(MessagePostProcessor.class);
        verify(amqp).convertAndSend(anyString(), anyString(), eq(43L), processor.capture());
        Message message = new Message(new byte[0], new MessageProperties());
        processor.getValue().postProcessMessage(message);
        assertThat(message.getMessageProperties().getHeaders()).doesNotContainKey("traceparent");

        ArgumentCaptor<MessageAttemptRecorder.Attempt> attempts =
                ArgumentCaptor.forClass(MessageAttemptRecorder.Attempt.class);
        verify(recorder, times(2)).record(attempts.capture());
        assertThat(attempts.getAllValues()).extracting(a -> a.traceId).containsOnlyNulls();
    }

    @Test
    void bindsOrderAndMessageMdcDuringSendAndClearsAfterwards() {
        AmqpTemplate amqp = mock(AmqpTemplate.class);
        MessageAttemptRecorder recorder = mock(MessageAttemptRecorder.class);
        when(recorder.newMessageId()).thenReturn("mid-9");
        when(recorder.newPublishAttemptId()).thenReturn("pub-9");

        AtomicReference<String> orderAtSend = new AtomicReference<>();
        AtomicReference<String> messageAtSend = new AtomicReference<>();
        AtomicReference<String> eventAtSend = new AtomicReference<>();
        try {
            doAnswer(invocation -> {
                orderAtSend.set(MDC.get("order_id"));
                messageAtSend.set(MDC.get("message_id"));
                eventAtSend.set(MDC.get("event_name"));
                return null;
            }).when(amqp).convertAndSend(anyString(), anyString(), any(), any(MessagePostProcessor.class));

            CancelOrderSender sender = new CancelOrderSender();
            ReflectionTestUtils.setField(sender, "amqpTemplate", amqp);
            ReflectionTestUtils.setField(sender, "messageAttemptRecorder", recorder);

            sender.sendMessage(77L, 1000L);
        } finally {
            MDC.clear();
        }

        // L1e：send 期间 MDC 带业务身份键（集中日志索引的 order_id/message_id 列由此可查），
        // 方法返回后恢复 —— 调用线程的 MDC 不许跨调用泄漏
        assertThat(orderAtSend.get()).isEqualTo("77");
        assertThat(messageAtSend.get()).isEqualTo("mid-9");
        assertThat(eventAtSend.get()).isEqualTo("order.cancel.delay");
        assertThat(MDC.get("order_id")).isNull();
        assertThat(MDC.get("message_id")).isNull();
        assertThat(MDC.get("event_name")).isNull();
    }
}
