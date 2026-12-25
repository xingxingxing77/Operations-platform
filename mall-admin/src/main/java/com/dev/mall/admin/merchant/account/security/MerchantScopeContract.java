package com.dev.mall.admin.merchant.account.security;

import com.dev.mall.common.annotation.MerchantScoped;
import com.dev.mall.common.annotation.PlatformOnly;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 商家面作用域契约（B-MT6）：启动期把「商家面接口缺 {@code @MerchantScoped}」变成起不来，
 * 而不是运行时才发现漏拦。
 *
 * <p>两条规则：
 * <ul>
 *   <li>路径匹配 {@code /merchant/**} 的 handler（公开登录口 {@code /merchant/login} 与公开注册口
 *       {@code /merchant/register} 除外）必须带 {@code @MerchantScoped}（类或方法），且不得带
 *       {@code @PlatformOnly}；</li>
 *   <li>路径匹配 {@code /admin/merchant/**} 的 handler 必须带 {@code @PlatformOnly}（平台显式声明）。</li>
 * </ul>
 *
 * <p>{@link #validate(Map)} 为包级静态入口，供阳性对照直接喂假 {@link HandlerMethod} 验证会抛错。
 * 任何一条不满足都在启动期抛 {@link IllegalStateException}，让测试上下文与真启动一起失败。
 */
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class MerchantScopeContract implements SmartInitializingSingleton {

    private final RequestMappingHandlerMapping handlerMapping;

    public MerchantScopeContract(
            @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping handlerMapping) {
        this.handlerMapping = handlerMapping;
    }

    @Override
    public void afterSingletonsInstantiated() {
        validate(handlerMapping.getHandlerMethods());
    }

    /**
     * 校验全部已注册的 {@code /merchant/**} 与 {@code /admin/merchant/**} handler 的注解声明。
     *
     * @throws IllegalStateException 列出所有违规（路径 + 控制器#方法），不静默放过任何一条
     */
    public static void validate(Map<RequestMappingInfo, HandlerMethod> handlerMethods) {
        List<String> violations = new ArrayList<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : handlerMethods.entrySet()) {
            RequestMappingInfo info = entry.getKey();
            HandlerMethod hm = entry.getValue();
            boolean merchantScoped = has(hm, MerchantScoped.class);
            boolean platformOnly = has(hm, PlatformOnly.class);
            String who = hm.getBeanType().getSimpleName() + "#" + hm.getMethod().getName();
            for (String pattern : info.getPatternValues()) {
                if ("/merchant/login".equals(pattern) || "/merchant/register".equals(pattern)) {
                    continue;
                }
                if (pattern.equals("/merchant") || pattern.startsWith("/merchant/")) {
                    if (!merchantScoped) {
                        violations.add("商家面接口缺 @MerchantScoped：" + who + " (" + pattern + ")");
                    }
                    if (platformOnly) {
                        violations.add("商家面接口误标 @PlatformOnly：" + who + " (" + pattern + ")");
                    }
                } else if (pattern.equals("/admin/merchant") || pattern.startsWith("/admin/merchant/")) {
                    if (!platformOnly) {
                        violations.add("平台商家管理接口缺 @PlatformOnly：" + who + " (" + pattern + ")");
                    }
                    if (merchantScoped) {
                        violations.add("平台商家管理接口误标 @MerchantScoped：" + who + " (" + pattern + ")");
                    }
                }
            }
        }
        if (!violations.isEmpty()) {
            throw new IllegalStateException("商家作用域启动契约校验失败：" + String.join("; ", violations));
        }
    }

    /** 方法级优先、类级兜底：两处任一标了就算声明过。 */
    static boolean has(HandlerMethod hm, Class<? extends java.lang.annotation.Annotation> annotationType) {
        return AnnotatedElementUtils.hasAnnotation(hm.getMethod(), annotationType)
                || AnnotatedElementUtils.hasAnnotation(hm.getBeanType(), annotationType);
    }
}
