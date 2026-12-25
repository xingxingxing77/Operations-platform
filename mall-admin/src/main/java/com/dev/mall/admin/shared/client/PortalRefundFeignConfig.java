package com.dev.mall.admin.shared.client;

import com.dev.mall.common.security.InternalAuthInterceptor;
import feign.RequestInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;

/**
 * 给发往 mall-portal 内部接口的 Feign 请求注入凭据头（机制与理由见 {@link PortalRefundClient}）。
 *
 * <p>类上刻意<strong>没有</strong> {@code @Configuration}/{@code @Component}：
 * 它由 {@code @FeignClient(configuration = ...)} 指给 Feign，Feign 会为每个客户端单独建一个子上下文，
 * 因此这个 bean 只作用于 {@link PortalRefundClient}，不会污染 mall-admin 自己的 MVC 请求链。
 * 一旦给它加上组件注解，它就会因 {@code @EnableFeignClients} 的扫描范围而被所有客户端共享。
 *
 * <p>凭据值刻意用不带默认值的 {@code ${mall.internal.token}}：占位符解析不到时，Feign 子上下文建立即失败，
 * 也就是「后台服务起不来/调不通」而不是「悄悄不带凭据」。
 */
public class PortalRefundFeignConfig {

    @Bean
    public RequestInterceptor internalTokenRequestInterceptor(@Value("${mall.internal.token}") String internalToken) {
        return template -> template.header(InternalAuthInterceptor.HEADER, internalToken);
    }
}
