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
 * 网关的全局跨域（CORS）配置：为所有路由注册一个统一的 CORS 过滤器。
 *
 * <p>本配置开启 allowCredentials（允许跨域请求携带 Cookie），因此来源必须取自白名单，
 * 不能用 "*" 放开全部来源，否则任意网站都能以当前登录用户的身份调用接口。
 */
@Configuration
public class GlobalCorsConfig {

    /**
     * 允许携带凭证跨域的来源清单。
     * 不能写死 "*"：allowedOriginPattern("*") + allowCredentials(true) 会把请求方的 Origin 原样回显并允许带 Cookie，
     * 任意来源都能拿到 Access-Control-Allow-Origin 与 Allow-Credentials: true 两个响应头，
     * 等于任意网站都能以当前登录用户的身份调用接口。
     * 默认只放开本机开发服务器；生产环境在 Nacos 的 mall-gateway 配置里覆盖为正式域名清单。
     */
    @Value("${mall.cors.allowed-origin-patterns:http://localhost:*,http://127.0.0.1:*}")
    private List<String> allowedOriginPatterns;

    /**
     * 构建作用于网关所有路由的 CORS 过滤器。
     */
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
     * 给 CORS 过滤器一个排在鉴权过滤器之前的执行顺序。
     *
     * <p>{@link CorsWebFilter} 自身不实现 {@link Ordered}，在 WebFlux 的过滤器排序里落到最低优先级；
     * 而鉴权用的 {@code SaReactorFilter} 排在它前面，且捕获到鉴权异常后会直接写出响应、不再向后调用过滤链，
     * CORS 过滤器就不会执行，401/403/「服务处理异常」这几类响应上永远没有
     * {@code Access-Control-Allow-Origin}，浏览器只能报成 "Network Error"，
     * 前端无法区分「会话过期」和「网关异常」。
     * 放在鉴权之前、而不是在鉴权配置的错误分支里手工补响应头：来源清单只此一份，
     * 预检、正常请求、异常响应三条路径一次覆盖。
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
