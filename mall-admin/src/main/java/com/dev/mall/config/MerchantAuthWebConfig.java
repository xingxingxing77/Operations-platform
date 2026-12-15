package com.dev.mall.config;

import com.dev.mall.component.MerchantAuthInterceptor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 商家面登录守卫的注册点：{@code /merchant/**} 走商家拦截器，登录口 {@code /merchant/login} 放行。
 *
 * <p>与 {@link AdminAuthWebConfig} 的分工：平台拦截器已排除 {@code /merchant/**}，两者作用域不重叠；
 * 平台侧 {@code /admin/merchant/**} 仍由平台拦截器用 {@code StpUtil} 守护。
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class MerchantAuthWebConfig implements WebMvcConfigurer {

    private final MerchantAuthInterceptor merchantAuthInterceptor;

    public MerchantAuthWebConfig(MerchantAuthInterceptor merchantAuthInterceptor) {
        this.merchantAuthInterceptor = merchantAuthInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(merchantAuthInterceptor)
                .addPathPatterns("/merchant/**")
                .excludePathPatterns("/merchant/login");
    }
}
