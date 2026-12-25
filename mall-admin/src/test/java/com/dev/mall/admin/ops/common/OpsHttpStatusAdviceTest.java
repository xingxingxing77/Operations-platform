package com.dev.mall.admin.ops.common;

import com.dev.mall.admin.ops.common.OpsHttpStatusAdvice;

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
 * {@code /ops/**} 响应体信封里的 code → 真实 HTTP 状态码的映射测试（不启动容器、不建 Spring 上下文）。
 *
 * <p>覆盖五种情况：① 4xx/5xx 的 code ⇒ 转成同值的 HTTP 状态码；② {@code /internal/**} 不改状态码
 * （服务间调用方只读响应体里的 code，契约保持原样）；③ code=202 ⇒ HTTP 202（已受理）；
 * ④ code=200 不动；⑤ 响应体不是 {@code CommonResult} 时不碰。
 * 各端点实际返回的状态码（404/409/400/503 与 202+Location）由已有的集成测试覆盖。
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
