package com.dev.mall.common.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 分页/批量入参守卫（{@link RequestParamGuardInterceptor}）的注册配置。
 * mall-admin 与 mall-portal 的启动类都扫到 com.dev.mall，所以这个 Bean 对两个服务同时生效；
 * mall-search 只扫自己的包，靠 {@code @Import} 接上。
 *
 * <p>必须限定 servlet 型 Web 应用：mall-gateway 的启动类也在 com.dev.mall 包下、同样依赖 mall-common，
 * 而 {@link RequestParamGuardInterceptor} 实现 {@code HandlerInterceptor}，方法签名里必然有
 * {@code HttpServletRequest}。反应式网关的 classpath 没有 jakarta.servlet，Spring 内省这个 bean 时
 * {@code getDeclaredMethods()} 会急切解析方法签名，导致启动直接失败：
 * {@code Failed to introspect Class [com.dev.mall.common.web.RequestParamGuardInterceptor]
 * / NoClassDefFoundError: jakarta/servlet/http/HttpServletRequest}。
 * 同族的 {@code WebLogAspect} 也加了同样的条件注解。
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

    /** 把守卫拦截器注册到所有路径上。 */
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
