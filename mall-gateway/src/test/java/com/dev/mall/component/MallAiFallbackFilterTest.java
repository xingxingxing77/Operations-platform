package com.dev.mall.component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.ConnectException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 网关降级信封的形状与拦截范围：只改 {@code /mall-ai/**} 的失败，其它路由的异常原样冒出去。
 *
 * <p>不起 Spring 上下文：直接构造 MockServerWebExchange 驱动 GlobalFilter，链条用
 * {@code Mono.error(...)} 模拟"mall-ai 连不上"。
 */
@DisplayName("A-P2 网关 mall-ai 降级信封")
class MallAiFallbackFilterTest {

    private final MallAiFallbackFilter filter = new MallAiFallbackFilter();
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("mall-ai 连不上 ⇒ 503 + code:50301 + Retry-After:5，响应体是 JSON 不是错误页")
    void connectionFailureBecomesJsonEnvelope() throws Exception {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/mall-ai/ops/scenarios").build());

        filter.filter(exchange, e -> Mono.error(new ConnectException("Connection refused"))).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(exchange.getResponse().getHeaders().getFirst("Retry-After")).isEqualTo("5");
        assertThat(exchange.getResponse().getHeaders().getContentType())
                .isEqualTo(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        String body = exchange.getResponse().getBodyAsString().block();
        JsonNode json = mapper.readTree(body);
        assertThat(json.get("code").asInt()).isEqualTo(50301);
        assertThat(json.get("message").asText()).contains("AI 服务暂不可用");
        assertThat(json.get("data").isNull()).isTrue();
    }

    @Test
    @DisplayName("响应超时（504 ResponseStatusException）同样收敛成 503 降级体")
    void timeoutBecomesEnvelopeToo() throws Exception {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/mall-ai/ops/workflows/1").build());
        RuntimeException timeout = new org.springframework.web.server.ResponseStatusException(
                HttpStatus.GATEWAY_TIMEOUT, "Response timeout");

        filter.filter(exchange, e -> Mono.error(timeout)).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        JsonNode json = mapper.readTree(exchange.getResponse().getBodyAsString().block());
        assertThat(json.get("code").asInt()).isEqualTo(50301);
    }

    @Test
    @DisplayName("其它路由的异常不被改写：仍按原异常冒出去")
    void otherRoutesAreUntouched() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/mall-admin/ops/workflows").build());

        // .block() 会把 Reactor 的异常包一层 ReactiveException，这里顺着 cause 再判一次。
        assertThatThrownBy(() -> filter.filter(exchange, e -> Mono.error(new ConnectException("x"))).block())
                .hasCauseInstanceOf(ConnectException.class);
        assertThat(exchange.getResponse().getStatusCode()).isNull();
    }

    @Test
    @DisplayName("mall-ai 正常返回时原样透传：不加降级头、不改状态码")
    void successIsPassedThrough() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/mall-ai/ops/scenarios").build());

        filter.filter(exchange, e -> {
            e.getResponse().setStatusCode(HttpStatus.OK);
            return e.getResponse().writeWith(Mono.just(e.getResponse().bufferFactory()
                    .wrap("{\"code\":200}".getBytes(StandardCharsets.UTF_8))));
        }).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange.getResponse().getHeaders().getFirst("Retry-After")).isNull();
        assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo("{\"code\":200}");
    }

    @Test
    @DisplayName("SSE 已经开始推流后不再硬写信封：异常继续上抛，避免破坏已提交的响应")
    void committedResponseIsNotOverwritten() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/mall-ai/ops/diagnosis/1/events").build());
        exchange.getResponse().setComplete().block();   // 模拟响应头已提交

        assertThatThrownBy(() -> filter.filter(exchange, e -> Mono.error(new ConnectException("x"))).block())
                .hasCauseInstanceOf(ConnectException.class);
    }
}
