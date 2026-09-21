package com.dev.mall.common.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 分页/批量入参守卫的注册点（T-29、T-30）。
 * mall-admin 与 mall-portal 的启动类都扫到 com.dev.mall，所以这个 Bean 对两个服务同时生效；
 * mall-search 只扫自己的包，靠 {@code @Import} 接上。
 *
 * ⚠️ **必须限定 servlet 型 Web 应用**（2026-09-21 统一步验实测）：`mall-gateway` 的启动类也在 `com.dev.mall`
 * 包下、同样依赖 mall-common，而 {@link RequestParamGuardInterceptor} 实现 {@code HandlerInterceptor} ⇒
 * 方法签名里必然有 `HttpServletRequest`。反应式网关的 classpath 没有 jakarta.servlet，Spring 内省这个
 * bean 时 {@code getDeclaredMethods()} 急切解析签名 → 启动直接失败：
 * {@code Failed to introspect Class [com.dev.mall.common.web.RequestParamGuardInterceptor]
 * / NoClassDefFoundError: jakarta/servlet/http/HttpServletRequest}（BUG-B4 那轮零 JVM 所以没暴露）。
 * 同族的另一处是 {@code WebLogAspect}，两边一起加了条件注解。
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class RequestParamGuardConfig {

    @Bean
    public RequestParamGuardInterceptor requestParamGuardInterceptor(
            @Value("${mall.web.max-page-size:100}") int maxPageSize,
            @Value("${mall.web.max-batch-ids:200}") int maxBatchIds) {
        return new RequestParamGuardInterceptor(maxPageSize, maxBatchIds);
    }

    @Bean
    public WebMvcConfigurer requestParamGuardMvcConfigurer(RequestParamGuardInterceptor guardInterceptor) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(guardInterceptor).addPathPatterns("/**");
            }
        };
    }
}
