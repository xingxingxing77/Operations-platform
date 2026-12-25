package com.dev.mall.admin.merchant.account.security;

import com.dev.mall.admin.merchant.account.security.MerchantAuditInterceptor;
import com.dev.mall.admin.merchant.account.security.MerchantAuthInterceptor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 商家面登录守卫与写操作审计的注册点：{@code /merchant/**} 先走商家拦截器（校验令牌/状态/作用域声明），
 * 再走审计拦截器（写请求结束后落一条审计）；公开的登录口 {@code /merchant/login} 与注册口
 * {@code /merchant/register} 都放行，不写操作审计。
 *
 * <p>与 {@link AdminAuthWebConfig} 的分工：平台拦截器已排除 {@code /merchant/**}，两者作用域不重叠；
 * 平台侧 {@code /admin/merchant/**} 仍由平台拦截器用 {@code StpUtil} 守护。
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class MerchantAuthWebConfig implements WebMvcConfigurer {

    private final MerchantAuthInterceptor merchantAuthInterceptor;
    private final MerchantAuditInterceptor merchantAuditInterceptor;

    public MerchantAuthWebConfig(MerchantAuthInterceptor merchantAuthInterceptor,
                                 MerchantAuditInterceptor merchantAuditInterceptor) {
        this.merchantAuthInterceptor = merchantAuthInterceptor;
        this.merchantAuditInterceptor = merchantAuditInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(merchantAuthInterceptor)
                .addPathPatterns("/merchant/**")
                .excludePathPatterns("/merchant/login", "/merchant/register");
        registry.addInterceptor(merchantAuditInterceptor)
                .addPathPatterns("/merchant/**")
                .excludePathPatterns("/merchant/login", "/merchant/register");
    }
}
