package com.dev.mall.common.trace;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W3C traceparent 解析/生成：合法头往返、外来版本、非法 ID/全 0/ff 版本。
 */
@DisplayName("W3C traceparent 解析与生成")
class W3cTraceContextTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN = "00f067aa0ba902b7";

    @Test
    void parsesSampledHeaderAndKeepsIds() {
        W3cTraceContext.TraceIds ids = W3cTraceContext.parse("00-" + TRACE + "-" + SPAN + "-01");

        assertThat(ids).isNotNull();
        assertThat(ids.traceId()).isEqualTo(TRACE);
        assertThat(ids.spanId()).isEqualTo(SPAN);
        assertThat(ids.sampled()).isTrue();
    }

    @Test
    void parsesNotSampledAndFutureVersionWithSuffix() {
        W3cTraceContext.TraceIds notSampled = W3cTraceContext.parse("00-" + TRACE + "-" + SPAN + "-00");
        assertThat(notSampled).isNotNull();
        assertThat(notSampled.sampled()).isFalse();

        W3cTraceContext.TraceIds future = W3cTraceContext.parse("01-" + TRACE + "-" + SPAN + "-01-extra");
        assertThat(future).isNotNull();
        assertThat(future.traceId()).isEqualTo(TRACE);
    }

    @Test
    void rejectsInvalidOrAllZeroIds() {
        assertThat(W3cTraceContext.parse("00-" + "0".repeat(32) + "-" + SPAN + "-01")).isNull();
        assertThat(W3cTraceContext.parse("00-" + TRACE + "-" + "0".repeat(16) + "-01")).isNull();
        assertThat(W3cTraceContext.parse("00-" + TRACE.toUpperCase() + "-" + SPAN + "-01")).isNull();
        assertThat(W3cTraceContext.parse("ff-" + TRACE + "-" + SPAN + "-01")).isNull();
        assertThat(W3cTraceContext.parse("garbage")).isNull();
        assertThat(W3cTraceContext.parse(null)).isNull();
    }

    @Test
    void formatsAndPadsLegacy16CharTraceId() {
        assertThat(W3cTraceContext.format(TRACE, SPAN, true))
                .isEqualTo("00-" + TRACE + "-" + SPAN + "-01");
        assertThat(W3cTraceContext.format("4bf92f3577b34da6", SPAN, false))
                .isEqualTo("00-00000000000000004bf92f3577b34da6-" + SPAN + "-00");
        assertThat(W3cTraceContext.format(null, SPAN, true)).isNull();
        assertThat(W3cTraceContext.format("not-hex", SPAN, true)).isNull();
    }
}
