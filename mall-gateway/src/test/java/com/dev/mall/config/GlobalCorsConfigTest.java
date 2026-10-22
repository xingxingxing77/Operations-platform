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
 * 跨域只放行白名单里的来源，防止「任意来源都能带凭证访问」这一类问题重新出现。
 * 修复前实测：{@code Origin: http://evil.example} 能拿回回显的 ACAO 加 {@code Allow-Credentials: true}。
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
        // 用预检请求触发 CORS 头：Spring 6.2 的 CorsWebFilter 对「方法/头都是 *」的简单请求会跳过写 CORS 头。
        // 预检要带 Access-Control-Request-Headers，且 URI 必须是绝对地址：相对路径的 MockServerHttpRequest
        // 会让 UrlBasedCorsConfigurationSource 匹配不到 "/**"，于是任何 origin 都拿 403 + 无 ACAO，
        // 那只能说明请求没构造对，不能当成「跨域清单生效了」。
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
        // 命中的 origin 只应写一个 ACAO 值；出现两个说明有两处都在设同一个跨域响应头
        assertThat(h5.getResponse().getHeaders().get("Access-Control-Allow-Origin")).hasSize(1);
    }
}
