package com.dev.mall.admin.shared.client;

import com.dev.mall.common.security.InternalAuthInterceptor;
import feign.RequestInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;

/**
 * 给发往 mall-search 内部写端点的 Feign 请求注入凭据头（见 {@link SearchIndexClient}）。
 *
 * <p>与 {@link PortalRefundFeignConfig} 同形状但<strong>刻意不共用一个类</strong>：
 * 那个类名字上属于退款链路，共享出去以后谁改它都会静默改掉索引同步的凭据行为。
 * 类上没有 {@code @Configuration}/{@code @Component}，只由 {@code @FeignClient(configuration = ...)}
 * 指给 Feign 的子上下文，不会污染 mall-admin 自己的 MVC 请求链。
 *
 * <p>凭据用不带默认值的 {@code ${mall.internal.token}}：解析不到就让 Feign 子上下文建不起来，
 * 也就是「调不通」而不是「悄悄不带凭据」。
 */
public class SearchIndexFeignConfig {

    @Bean
    public RequestInterceptor internalTokenRequestInterceptor(@Value("${mall.internal.token}") String internalToken) {
        return template -> template.header(InternalAuthInterceptor.HEADER, internalToken);
    }
}
