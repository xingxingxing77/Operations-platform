package com.dev.mall.portal.ops.component;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * L1c 跨 trace 关系写入：上游 traceparent → 下游消费 span 的关系行；
 * 缺头/缺 messageId 不写、失败不抛、关闭开关零写。
 */
@DisplayName("L1c trace link 写入")
class TraceLinkRecorderTest {

    private static final String UPSTREAM_TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String UPSTREAM_SPAN = "00f067aa0ba902b7";
    private static final String CONSUMER_TRACE = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String CONSUMER_SPAN = "bbbbbbbbbbbbbbbb";

    private static Message message(String traceparent, String messageId) {
        MessageProperties properties = new MessageProperties();
        if (messageId != null) {
            properties.setMessageId(messageId);
        }
        if (traceparent != null) {
            properties.setHeader("traceparent", traceparent);
        }
        return new Message(new byte[0], properties);
    }

    private static Span consumerSpan() {
        Span span = mock(Span.class);
        TraceContext context = mock(TraceContext.class);
        when(span.context()).thenReturn(context);
        when(context.traceId()).thenReturn(CONSUMER_TRACE);
        when(context.spanId()).thenReturn(CONSUMER_SPAN);
        return span;
    }

    @Test
    void writesLinkFromUpstreamHeaderToConsumerSpan() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TraceLinkRecorder recorder = new TraceLinkRecorder(jdbc, true);

        recorder.linkFromMessage(
                message("00-" + UPSTREAM_TRACE + "-" + UPSTREAM_SPAN + "-01", "mid-1"),
                42L, consumerSpan());

        verify(jdbc).update(contains("INSERT IGNORE INTO ops_trace_link"), eq(UPSTREAM_TRACE), eq(UPSTREAM_SPAN),
                eq(CONSUMER_TRACE), eq(CONSUMER_SPAN), eq("mq_publish_consume"), eq("mid-1"),
                eq("order"), eq("42"), eq(42L), isNull(), any(Timestamp.class), any(Timestamp.class),
                eq("portal"));
        verify(jdbc).update(contains("INSERT IGNORE"), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void missingHeaderOrMessageIdWritesNothing() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TraceLinkRecorder recorder = new TraceLinkRecorder(jdbc, true);

        recorder.linkFromMessage(message(null, "mid-1"), 42L, consumerSpan());
        recorder.linkFromMessage(message("00-" + UPSTREAM_TRACE + "-" + UPSTREAM_SPAN + "-01", null),
                42L, consumerSpan());
        recorder.linkFromMessage(message("garbage", "mid-1"), 42L, consumerSpan());

        verifyNoInteractions(jdbc);
    }

    @Test
    void disabledSwitchWritesNothing() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TraceLinkRecorder recorder = new TraceLinkRecorder(jdbc, false);

        recorder.linkFromMessage(
                message("00-" + UPSTREAM_TRACE + "-" + UPSTREAM_SPAN + "-01", "mid-1"),
                42L, consumerSpan());

        verifyNoInteractions(jdbc);
        assertThatCode(() -> recorder.linkFromMessage(null, null, null)).doesNotThrowAnyException();
    }

    @Test
    void dbFailureIsSwallowedAndDoesNotBlockBusiness() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        doThrow(new RuntimeException("table missing")).when(jdbc).update(anyString(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        TraceLinkRecorder recorder = new TraceLinkRecorder(jdbc, true);

        assertThatCode(() -> recorder.linkFromMessage(
                message("00-" + UPSTREAM_TRACE + "-" + UPSTREAM_SPAN + "-01", "mid-1"),
                42L, consumerSpan())).doesNotThrowAnyException();
    }

    @Test
    void noConsumerSpanOrNoMessageWritesNothing() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TraceLinkRecorder recorder = new TraceLinkRecorder(jdbc, true);

        recorder.linkFromMessage(message("00-" + UPSTREAM_TRACE + "-" + UPSTREAM_SPAN + "-01", "mid-1"),
                42L, null);
        recorder.linkFromMessage(null, 42L, consumerSpan());

        verify(jdbc, never()).update(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
    }
}
