package com.dev.mall.component;

import com.dev.mall.common.api.CommonResult;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MO-D104-{@code WO-4}：{@code /ops/**} 信封 code → 真 HTTP 状态码的映射判据（无容器、无 Spring 上下文）。
 *
 * <p>五格：① 4xx/5xx code ⇒ 同值状态；② {@code /internal/**} 不动（服务间契约保持信封）；③ code=202 ⇒
 * HTTP 202（受理）；④ code=200 不动；⑤ 非 {@code CommonResult} body 不碰。
 * 端点级读数在既有 IT（404/409/400/503 与 202+Location）里。
 */
class OpsHttpStatusAdviceTest {

    private final OpsHttpStatusAdvice advice = new OpsHttpStatusAdvice();

    private record Probe(MockHttpServletResponse response) {
    }

    private Probe write(String path, CommonResult<?> body) {
        MockHttpServletRequest servletRequest = new MockHttpServletRequest("POST", path);
        ServerHttpRequest request = new ServletServerHttpRequest(servletRequest);
        MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        ServerHttpResponse response = new ServletServerHttpResponse(servletResponse);
        advice.beforeBodyWrite(body, null, MediaType.APPLICATION_JSON, null, request, response);
        return new Probe(servletResponse);
    }

    /** 只有子类能调 CommonResult 的 protected 构造（execute 的 CodeResult 就是这条形状）。 */
    private static final class CodeProbe extends CommonResult<Map<String, Object>> {
        CodeProbe(long code, String message) {
            super(code, message, Map.of());
        }
    }

    @Test
    void errorCodesBecomeTheSameHttpStatus() {
        for (int code : new int[]{400, 404, 409, 423, 500, 503}) {
            Probe probe = write("/ops/diagnoses/1/cancel", new CodeProbe(code, "E" + code));
            assertThat(probe.response().getStatus()).as("code=%s 必须翻成同值 HTTP 状态", code).isEqualTo(code);
        }
    }

    @Test
    void internalPathsKeepTheEnvelope() {
        Probe probe = write("/internal/ai/ticket/operator", new CodeProbe(409, "OPS_X"));
        assertThat(probe.response().getStatus()).as("服务间 /internal/** 的口径不动").isEqualTo(200);
    }

    @Test
    void acceptedCodeBecomes202() {
        Probe probe = write("/ops/repair-plans/9/execute", new CodeProbe(202, "OPS_EXECUTION_ACCEPTED"));
        assertThat(probe.response().getStatus()).isEqualTo(HttpStatus.ACCEPTED.value());
    }

    @Test
    void successStays200() {
        Probe probe = write("/ops/incidents", CommonResult.success(Map.of("ok", true)));
        assertThat(probe.response().getStatus()).isEqualTo(200);
    }

    @Test
    void nonCommonResultBodyIsIgnored() {
        MockHttpServletRequest servletRequest = new MockHttpServletRequest("GET", "/ops/actions");
        ServerHttpRequest request = new ServletServerHttpRequest(servletRequest);
        MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        ServerHttpResponse response = new ServletServerHttpResponse(servletResponse);
        Object body = advice.beforeBodyWrite(Map.of("status", "UP"), null, MediaType.APPLICATION_JSON, null,
                request, response);
        assertThat(body).isEqualTo(Map.of("status", "UP"));
        assertThat(servletResponse.getStatus()).isEqualTo(200);
    }
}
