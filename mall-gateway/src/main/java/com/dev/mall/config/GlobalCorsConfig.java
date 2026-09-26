package com.dev.mall.config;

import cn.dev33.satoken.util.SaTokenConsts;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsConfigurationSource;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;
import org.springframework.web.util.pattern.PathPatternParser;

import java.util.List;

/**
 * 全局跨域配置
 * 注意：前端从网关进行调用时需要配置
 */
@Configuration
public class GlobalCorsConfig {

    /**
     * 允许携带凭证跨域的来源清单。
     * 🔴 不能再写死 `*`：`allowedOriginPattern("*") + allowCredentials(true)` 会把请求方的 Origin 原样回显并允许带 Cookie，
     * 等于「任意网站都能以当前登录用户的身份读后台接口」（实测：给 evil.example 也回了 ACAO + Allow-Credentials: true）。
     * 默认只放开本机 dev server；生产要在 Nacos 的 mall-gateway 配置里换成运营给的域名清单。
     */
    @Value("${mall.cors.allowed-origin-patterns:http://localhost:*,http://127.0.0.1:*}")
    private List<String> allowedOriginPatterns;

    @Bean
    public CorsWebFilter corsFilter() {
        CorsConfiguration config = new CorsConfiguration();
        config.addAllowedMethod("*");
        config.setAllowedOriginPatterns(allowedOriginPatterns);
        config.addAllowedHeader("*");
        config.setAllowCredentials(true);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource(new PathPatternParser());
        source.registerCorsConfiguration("/**", config);

        return new OrderedCorsWebFilter(source);
    }

    /**
     * P-24：给 CORS 过滤器一个排在鉴权之前的顺序。
     * 🔴 {@link CorsWebFilter} 自己不实现 {@link Ordered} ⇒ 在 WebFlux 的过滤器排序里落到
     * {@code LOWEST_PRECEDENCE}，而鉴权用的 {@code SaReactorFilter} 是 {@code @Order(-100)}：它捕获鉴权异常后
     * 是**自己 writeWith 写响应、不再往下走 chain**（SaReactorFilter.java:140-142），于是 CORS 过滤器压根没被执行，
     * 401/403/「服务处理异常」三类响应体上永远没有 {@code Access-Control-Allow-Origin} ——
     * 浏览器把它报成 "Network Error"，前端就只能把「会话过期」和「网关挂了」读成同一件事。
     * 放在鉴权之前而不是在 {@code SaTokenConfig} 的错误分支里手写头：来源清单只此一份，且预检/正常/异常三条支路一次覆盖。
     */
    static class OrderedCorsWebFilter extends CorsWebFilter implements Ordered {

        OrderedCorsWebFilter(CorsConfigurationSource source) {
            super(source);
        }

        @Override
        public int getOrder() {
            return SaTokenConsts.ASSEMBLY_ORDER - 1;
        }
    }

}
