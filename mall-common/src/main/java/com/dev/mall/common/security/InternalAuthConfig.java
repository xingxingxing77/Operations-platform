package com.dev.mall.common.security;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 内部凭据守卫的注册点（T-13 落地形态，决策记录 D41）。
 *
 * <p>注册形状照 {@code RequestParamGuardConfig}：mall-admin 与 mall-portal 的启动类都扫到 {@code com.dev.mall}，
 * 所以这个 bean 对两个服务同时生效；mall-search 只扫自己的包，将来接写侧守卫时用 {@code @Import} 接上。
 *
 * <p>⚠️ <strong>必须限定 servlet 型 Web 应用</strong>（同 D40 那条实测教训）：{@code mall-gateway} 的启动类也在
 * {@code com.dev.mall} 包下、同样依赖 mall-common，而 {@link InternalAuthInterceptor} 实现
 * {@code HandlerInterceptor} ⇒ 方法签名里必然有 {@code HttpServletRequest}；反应式网关的 classpath 没有
 * jakarta.servlet，Spring 内省这个 bean 时 {@code getDeclaredMethods()} 会急切解析签名并直接启动失败。
 *
 * <p>路径用 {@link InternalAuthInterceptor#PATH_PATTERN} 前缀而不是逐个登记端点：新增内部接口只要放进
 * {@code /internal/} 前缀就自动被守卫覆盖，漏登记这种"忘了加保护"的失败模式被结构性排除。
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class InternalAuthConfig {

    /**
     * 这里刻意用不带默认值的 {@code ${mall.internal.token}}：占位符解析不到会抛
     * {@code IllegalArgumentException: Could not resolve placeholder}，与构造器里的空白检查一起
     * 构成「没配 key 就起不来」。配了空串同样起不来。
     */
    /**
     * MeterRegistry 走 ObjectProvider 而不是直接注入：mall-common 对 micrometer-core 是
     * {@code provided} 依赖（只为编译，不替下游决定运行时），所以"没有 registry"是合法状态 ——
     * 那种情况下鉴权照做、只出 WARN 日志。把它做成必填等于让可观测性变成新的启动失败原因。
     */
    @Bean
    public InternalAuthInterceptor internalAuthInterceptor(
            @Value("${mall.internal.token}") String internalToken,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        // 🔴 实测教训（2026-09-22 OPS-1）：Boot 会同时注册 compositeMeterRegistry 与具体 registry，
        // 且它们都不带 @Primary ⇒ getIfAvailable() 在多候选时**静默返回 null**，
        // 表现就是"日志有拒绝、指标永远 404"这种最难发现的失效。必须优先取 composite：
        // 只有绑到 composite，计数器才会同时出现在 /actuator/metrics 与各导出器上。
        MeterRegistry registry = meterRegistryProvider.orderedStream()
                .filter(CompositeMeterRegistry.class::isInstance)
                .findFirst()
                .orElseGet(meterRegistryProvider::getIfAvailable);
        return new InternalAuthInterceptor(internalToken, registry);
    }

    @Bean
    public WebMvcConfigurer internalAuthMvcConfigurer(InternalAuthInterceptor internalAuthInterceptor) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(internalAuthInterceptor)
                        .addPathPatterns(InternalAuthInterceptor.PATH_PATTERN);
            }
        };
    }
}
