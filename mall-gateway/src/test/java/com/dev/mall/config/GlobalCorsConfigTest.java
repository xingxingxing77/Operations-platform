package com.dev.mall.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.cors.reactive.CorsWebFilter;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BUG-B2 的 T-12（CORS 任意源带凭证）进回归网。
 * 改前实测：{@code Origin: http://evil.example} 能拿回回显的 ACAO + {@code Allow-Credentials: true}。
 */
class GlobalCorsConfigTest {

    private CorsWebFilter corsWebFilter;

    @BeforeEach
    void setUp() {
        GlobalCorsConfig config = new GlobalCorsConfig();
        ReflectionTestUtils.setField(config, "allowedOriginPatterns",
                new ArrayList<>(List.of("http://localhost:*", "http://127.0.0.1:*")));
        corsWebFilter = config.corsFilter();
    }

    private MockServerWebExchange exchangeWithOrigin(String origin) {
        // 用预检请求做判据：Spring 6.2 的 CorsWebFilter 对「方法/头都是 *」的简单请求会跳过写 CORS 头。
        // 🔴 预检要带 Access-Control-Request-Headers，且 URI 必须是绝对地址：相对路径的 MockServerHttpRequest
        // 让 UrlBasedCorsConfigurationSource 匹配不到 "/**"，于是任何 origin 都拿 403 + 无 ACAO，
        // 会把「工装没配好」读成「跨域清单生效了」。
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.options("http://localhost:8080/mall-admin/brand/list")
                .header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "content-type");
        if (origin != null) {
            request = request.header("Origin", origin);
        }
        MockServerWebExchange exchange = MockServerWebExchange.from(request.build());
        corsWebFilter.filter(exchange, e -> e.getResponse().setComplete()).block();
        return exchange;
    }

    @Test
    @DisplayName("T-12 反证：清单外的 Origin 被 403 且拿不到 ACAO；阳性对照：本机 dev server 回显 Origin 并带凭证、只有一个 ACAO")
    void onlyListedOriginsGetCredentialsAllowed() {
        MockServerWebExchange evil = exchangeWithOrigin("http://evil.example");
        assertThat(evil.getResponse().getStatusCode().value()).isEqualTo(403);
        assertThat(evil.getResponse().getHeaders().get("Access-Control-Allow-Origin")).isNull();

        MockServerWebExchange h5 = exchangeWithOrigin("http://localhost:5174");
        assertThat(h5.getResponse().getHeaders().getFirst("Access-Control-Allow-Origin")).isEqualTo("http://localhost:5174");
        assertThat(h5.getResponse().getHeaders().getFirst("Access-Control-Allow-Credentials")).isEqualTo("true");
        // 双 ACAO 头是 B2 那轮否掉的二手断言，这里把它钉成断言：清单命中时只能有一个值
        assertThat(h5.getResponse().getHeaders().get("Access-Control-Allow-Origin")).hasSize(1);
    }
}
