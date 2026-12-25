package com.dev.mall.admin.merchant.account.security;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.jwt.exception.SaJwtException;
import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.annotation.MerchantScoped;
import com.dev.mall.common.annotation.PlatformOnly;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.constant.MerchantConstant;
import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.mapper.UmsMerchantMapper;
import com.dev.mall.mapper.UmsMerchantUserMapper;
import com.dev.mall.model.UmsMerchant;
import com.dev.mall.model.UmsMerchantUser;
import com.dev.mall.admin.merchant.account.security.StpMerchantUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 商家面接口登录守卫：校验商家令牌 → 每次请求复查账号与商家启停状态 → 写 MerchantContext。
 *
 * <p>关键约束：
 * <ul>
 *   <li>只认 {@code StpMerchantUtil}（loginType=merchantLogin）的令牌；平台令牌打商家接口回 403，
 *       无令牌/畸形令牌/失效令牌回 401；失败直接写真 HTTP 状态码，不放给全局异常处理器洗成 200；</li>
 *   <li>每次请求都按 loginId 回查 {@code ums_merchant_user} 与 {@code ums_merchant} 的状态：
 *       平台禁用商家时虽会注销会话，但即便会话没被清掉（或状态被别的路径改了），
 *       这一步也必须把禁用商家的旧令牌挡在 401——这是 B-MT1 变异证明要钉的守卫；</li>
 *   <li>请求结束一律清理 {@link MerchantContext}，线程池复用时不把上一请求的商家带给下一请求。</li>
 * </ul>
 */
@Component
public class MerchantAuthInterceptor implements HandlerInterceptor {

    private static final Logger LOGGER = LoggerFactory.getLogger(MerchantAuthInterceptor.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final UmsMerchantUserMapper merchantUserMapper;
    private final UmsMerchantMapper merchantMapper;

    public MerchantAuthInterceptor(UmsMerchantUserMapper merchantUserMapper,
                                   UmsMerchantMapper merchantMapper) {
        this.merchantUserMapper = merchantUserMapper;
        this.merchantMapper = merchantMapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        // B-MT6：@MerchantScoped 从“标记”变成真闸门——进控制器前先核对声明；缺声明兜底 500，误标 @PlatformOnly 按跨面 403。
        if (handler instanceof HandlerMethod hm && !isPublicAuth(request)) {
            if (MerchantScopeContract.has(hm, PlatformOnly.class)) {
                LOGGER.warn("平台接口误入商家面被拒 uri={}", request.getRequestURI());
                return reject(response, HttpServletResponse.SC_FORBIDDEN,
                        "MERCHANT_REALM_FORBIDDEN: 商家接口不接受平台令牌");
            }
            if (!MerchantScopeContract.has(hm, MerchantScoped.class)) {
                LOGGER.error("商家面接口缺 @MerchantScoped uri={} handler={}#{}", request.getRequestURI(),
                        hm.getBeanType().getSimpleName(), hm.getMethod().getName());
                return reject(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                        "MERCHANT_SCOPE_MISSING: 商家面接口未声明作用域");
            }
        }
        try {
            StpMerchantUtil.checkLogin();
        } catch (NotLoginException | SaJwtException e) {
            if (isPlatformLoggedIn()) {
                LOGGER.warn("平台令牌访问商家接口被拒 uri={}", request.getRequestURI());
                return reject(response, HttpServletResponse.SC_FORBIDDEN,
                        "MERCHANT_REALM_FORBIDDEN: 商家接口不接受平台令牌");
            }
            return reject(response, HttpServletResponse.SC_UNAUTHORIZED,
                    "MERCHANT_UNAUTHENTICATED: 缺少商家登录态");
        }

        Long userLoginId;
        try {
            userLoginId = StpMerchantUtil.getLoginIdAsLong();
        } catch (RuntimeException e) {
            StpMerchantUtil.logout();
            return reject(response, HttpServletResponse.SC_UNAUTHORIZED,
                    "MERCHANT_UNAUTHENTICATED: 商家登录态无效");
        }
        UmsMerchantUser user = merchantUserMapper.selectByPrimaryKey(userLoginId);
        if (user == null || !Integer.valueOf(MerchantConstant.USER_STATUS_ENABLED).equals(user.getStatus())) {
            LOGGER.warn("商家账号不可用或被禁用 uri={} userId={}", request.getRequestURI(), userLoginId);
            StpMerchantUtil.logout();
            return reject(response, HttpServletResponse.SC_UNAUTHORIZED, "MERCHANT_DISABLED: 商家账号已禁用");
        }
        UmsMerchant merchant = merchantMapper.selectByPrimaryKey(user.getMerchantId());
        if (merchant == null
                || !Integer.valueOf(MerchantConstant.MERCHANT_STATUS_APPROVED).equals(merchant.getStatus())) {
            LOGGER.warn("商家未启用或已被禁用 uri={} merchantId={}", request.getRequestURI(), user.getMerchantId());
            StpMerchantUtil.logout();
            return reject(response, HttpServletResponse.SC_UNAUTHORIZED, "MERCHANT_DISABLED: 商家未启用或已被禁用");
        }
        MerchantContext.set(new MerchantContext.Identity(
                merchant.getId(), user.getId(), user.getUsername(), user.getRole(), user.getNickName()));
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        MerchantContext.clear();
    }

    private static boolean isPublicAuth(HttpServletRequest request) {
        if (!"POST".equalsIgnoreCase(request.getMethod()) || request.getRequestURI() == null) {
            return false;
        }
        String uri = request.getRequestURI();
        return uri.endsWith("/merchant/login") || uri.endsWith("/merchant/register");
    }

    private boolean isPlatformLoggedIn() {
        try {
            return StpUtil.isLogin();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getOutputStream().write(
                OBJECT_MAPPER.writeValueAsBytes(CommonResult.failed((long) status, message, null)));
        return false;
    }
}
