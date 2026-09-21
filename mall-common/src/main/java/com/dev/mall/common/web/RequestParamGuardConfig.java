package com.dev.mall.common.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 分页/批量入参守卫的注册点（T-29、T-30）。
 * mall-admin 与 mall-portal 的启动类都扫到 com.dev.mall，所以这个 Bean 对两个服务同时生效；
 * mall-search 只扫自己的包，不受影响。
 */
@Configuration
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
