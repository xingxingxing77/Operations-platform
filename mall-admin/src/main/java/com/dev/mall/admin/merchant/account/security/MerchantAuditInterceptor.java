package com.dev.mall.admin.merchant.account.security;

import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.admin.merchant.account.service.MerchantAuditService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;

/**
 * 商家面写操作审计拦截器（B-MT6）：在 {@link MerchantAuthInterceptor} 放行之后取当前商家身份，
 * 请求结束后为每个非 GET 的 {@code /merchant/**} 请求落一条审计（谁、哪个商家、什么动作、对象 id）。
 *
 * <p>关键约束：
 * <ul>
 *   <li>商家/操作人只从 {@link MerchantContext} 取，不采信请求体/查询参数里自报的 merchantId；</li>
 *   <li>动作 = 控制器简名#方法名；对象 id = 路径变量（id/pid/skuId）与批量 {@code ids} 参数拼装，
 *       无对象 id 的创建/上传/登出记 null（不伪造）；</li>
 *   <li>失败请求也落审计（http_status 记 4xx/5xx），成功与越权尝试都能追溯；</li>
 *   <li>身份与动作先缓存在 request attribute，避免依赖 afterCompletion 的逆序执行。</li>
 * </ul>
 */
@Component
public class MerchantAuditInterceptor implements HandlerInterceptor {

    static final String ATTR_IDENTITY = MerchantAuditInterceptor.class.getName() + ".identity";
    static final String ATTR_ACTION = MerchantAuditInterceptor.class.getName() + ".action";
    static final String ATTR_TARGET_ID = MerchantAuditInterceptor.class.getName() + ".targetId";

    private final MerchantAuditService auditService;

    public MerchantAuditInterceptor(MerchantAuditService auditService) {
        this.auditService = auditService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod hm)) {
            return true;
        }
        if (!isWriteMethod(request.getMethod())) {
            return true;
        }
        MerchantContext.Identity identity = MerchantContext.current();
        if (identity == null) {
            return true;
        }
        request.setAttribute(ATTR_IDENTITY, identity);
        request.setAttribute(ATTR_ACTION,
                hm.getBeanType().getSimpleName() + "#" + hm.getMethod().getName());
        request.setAttribute(ATTR_TARGET_ID, resolveTargetId(request));
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        Object identity = request.getAttribute(ATTR_IDENTITY);
        if (!(identity instanceof MerchantContext.Identity who)) {
            return;
        }
        Object action = request.getAttribute(ATTR_ACTION);
        Object targetId = request.getAttribute(ATTR_TARGET_ID);
        auditService.record(who,
                action == null ? null : action.toString(),
                targetId == null ? null : targetId.toString(),
                response.getStatus());
    }

    /** 对象 id：路径模板变量（如 id=12）与批量 ids 参数拼成一行，供平台审计页按对象倒查。 */
    static String resolveTargetId(HttpServletRequest request) {
        StringBuilder sb = new StringBuilder();
        Object attr = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (attr instanceof Map<?, ?> vars) {
            for (Map.Entry<?, ?> entry : vars.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                append(sb, entry.getKey() + "=" + entry.getValue());
            }
        }
        String[] ids = request.getParameterValues("ids");
        if (ids != null && ids.length > 0) {
            append(sb, "ids=" + String.join(",", ids));
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static void append(StringBuilder sb, String part) {
        if (sb.length() > 0) {
            sb.append(';');
        }
        sb.append(part);
    }

    private static boolean isWriteMethod(String method) {
        return "POST".equalsIgnoreCase(method)
                || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method)
                || "DELETE".equalsIgnoreCase(method);
    }
}
