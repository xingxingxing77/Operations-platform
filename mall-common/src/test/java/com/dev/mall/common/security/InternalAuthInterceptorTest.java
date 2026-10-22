package com.dev.mall.common.security;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内部接口凭据守卫（{@link InternalAuthInterceptor}）的单测：不需要任何中间件，随 {@code mvn -o test} 默认可跑。
 *
 * <p>用例顺序是刻意安排的：<strong>先验证正向（正确凭据必须放行）</strong>，再断言"被拒"。
 * 反证类断言若没有正向对照，「接口本来就不通」会伪装成「鉴权生效」。
 */
class InternalAuthInterceptorTest {

    /** 只用于本类断言的一枚串，形态上"一眼不可能是真凭据"，不往仓库里落任何像密钥的字面量（同 PortalHttpChainIT 的约定） */
    private static final String TOKEN = "unit-test-only-token-" + java.util.UUID.randomUUID();

    private final InternalAuthInterceptor guard = new InternalAuthInterceptor(TOKEN);

    private MockHttpServletRequest internalRequest() {
        return new MockHttpServletRequest("POST", "/internal/returnApply/9/refund");
    }

    @Test
    void rightTokenPasses() throws Exception {
        MockHttpServletRequest request = internalRequest();
        request.addHeader(InternalAuthInterceptor.HEADER, TOKEN);

        assertTrue(guard.preHandle(request, new MockHttpServletResponse(), null), "正确凭据必须放行（阳性对照）");
    }

    @Test
    void missingTokenIsRejectedWithRealHttp401() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(guard.preHandle(internalRequest(), response, null));

        // 真 401 是刻意的：Feign 只对 4xx/5xx 抛异常，回 200 会让后台把"被拒"当成"退款成功"
        assertEquals(401, response.getStatus());
        String body = response.getContentAsString();
        assertTrue(body.contains("\"code\":401"), body);
        assertTrue(response.getContentType().contains("UTF-8"), response.getContentType());
    }

    @Test
    void wrongTokenIsRejected() throws Exception {
        MockHttpServletRequest request = internalRequest();
        request.addHeader(InternalAuthInterceptor.HEADER, "guessed-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(guard.preHandle(request, response, null));
        assertEquals(401, response.getStatus());
    }

    /**
     * 空凭据必须让服务起不来。放行空值等于把「忘了配置」变成「内部接口接受空凭据」，
     * 而空串是可以被调用方原样带上的 —— 这条断言就是那扇门。
     */
    @Test
    void blankTokenFailsLoudAtConstruction() {
        assertThrows(IllegalStateException.class, () -> new InternalAuthInterceptor(null));
        assertThrows(IllegalStateException.class, () -> new InternalAuthInterceptor(""));
        assertThrows(IllegalStateException.class, () -> new InternalAuthInterceptor("   "));
    }

    @Test
    void rejectedResponseDoesNotLeakTheExpectedToken() throws Exception {
        MockHttpServletRequest request = internalRequest();
        request.addHeader(InternalAuthInterceptor.HEADER, "wrong");
        MockHttpServletResponse response = new MockHttpServletResponse();

        guard.preHandle(request, response, null);

        assertFalse(response.getContentAsString().contains(TOKEN), "响应体里不得出现期望凭据");
    }

    @Test
    void eachRejectionIncrementsTheReasonTaggedCounter() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        InternalAuthInterceptor guarded = new InternalAuthInterceptor(TOKEN, registry);

        assertFalse(guarded.preHandle(internalRequest(), new MockHttpServletResponse(), null));
        MockHttpServletRequest wrong = internalRequest();
        wrong.addHeader(InternalAuthInterceptor.HEADER, "wrong");
        assertFalse(guarded.preHandle(wrong, new MockHttpServletResponse(), null));

        // tag 只有 reason：路径带 {id} 不能当 tag（基数无上限），它留在 WARN 日志里
        assertEquals(1.0, registry.get(InternalAuthInterceptor.METRIC_REJECTED).tag("reason", "missing-header").counter().count());
        assertEquals(1.0, registry.get(InternalAuthInterceptor.METRIC_REJECTED).tag("reason", "token-mismatch").counter().count());
    }

    @Test
    void missingMeterRegistryStillRejectsInsteadOfBreaking() throws Exception {
        // provided 依赖的含义：下游没有 actuator 时鉴权必须照常生效，可观测性不能变成新的启动/运行失败原因
        InternalAuthInterceptor guarded = new InternalAuthInterceptor(TOKEN, null);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(guarded.preHandle(internalRequest(), response, null));
        assertEquals(401, response.getStatus());
    }

    @Test
    void rejectedLogAndBodyNeverContainTheExpectedToken() throws Exception {
        // 凭据值既不进响应体也不进 tag —— 只断响应体（日志侧由 reason 枚举保证，见 reject 的注释）
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        InternalAuthInterceptor guarded = new InternalAuthInterceptor(TOKEN, registry);
        MockHttpServletRequest request = internalRequest();
        request.addHeader(InternalAuthInterceptor.HEADER, TOKEN + "-suffix");
        MockHttpServletResponse response = new MockHttpServletResponse();

        guarded.preHandle(request, response, null);

        String body = response.getContentAsString();
        assertFalse(body.contains(TOKEN), body);
        assertTrue(registry.find(InternalAuthInterceptor.METRIC_REJECTED).counter().count() > 0);
        // tag 值只有两个固定枚举，杜绝把凭据或带 id 的路径塞进标签
        assertEquals("[tag(reason=token-mismatch)]",
                registry.find(InternalAuthInterceptor.METRIC_REJECTED).counter().getId().getTags().toString());
    }

}
