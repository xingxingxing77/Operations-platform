package com.dev.mall.common.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内部凭据守卫单测：不需要任何中间件，随 mvn -o test 默认可跑。
 *
 * <p>这里的判据顺序是刻意排的：<strong>先跑正向（正确凭据必须放行）</strong>，再断"被拒"。
 * 反证类判据没有阳性对照时，「接口本来就不通」会伪装成「鉴权生效」。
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
}
