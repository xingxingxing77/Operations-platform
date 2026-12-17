package com.dev.mall.common.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记平台管理员专用接口（B-MT6）：只允许平台后台 {@code StpUtil} 令牌访问，
 * 商家面令牌一律 403（{@code MERCHANT_REALM_FORBIDDEN}）。
 *
 * <p>与 {@link MerchantScoped} 互斥：平台商家管理接口（{@code /admin/merchant/**}）用本注解显式声明
 * 不受商家上下文约束；商家面 {@code /merchant/**} 的 handler 若误标本注解，商家拦截器按跨面拒绝。
 * 启动期契约（{@code MerchantScopeContract}）与 {@code MerchantScopeScanTest} 会核对这两条。
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface PlatformOnly {
}
