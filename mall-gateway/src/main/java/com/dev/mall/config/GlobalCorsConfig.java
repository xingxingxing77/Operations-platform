package com.dev.mall.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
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

        return new CorsWebFilter(source);
    }

}
