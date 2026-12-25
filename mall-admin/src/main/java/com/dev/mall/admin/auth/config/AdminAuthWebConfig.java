package com.dev.mall.admin.auth.config;

import com.dev.mall.admin.shared.observability.OpsLogMdcInterceptor;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.jwt.exception.SaJwtException;
import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 后台登录守卫：mall-admin 服务自身的登录校验。
 *
 * <p>背景：mall-admin 直连端口此前没有任何登录校验 —— 经网关 :8201 那条由 mall-gateway 的
 * SaTokenConfig 守（{@code /mall-admin/** ⇒ StpUtil.checkLogin()}），而直连这条路匿名可调全部业务口，
 * {@code DELETE /sku/delete/{pid}/{skuId}} 匿名可写就是这么暴露的。
 * 本类把「后台登录态」这道门补到服务自身；网关的白名单与路由不动。
 *
 * <p>失败体 = <b>真 HTTP 401</b> + CommonResult JSON，形状照 mall-common 的
 * {@code InternalAuthInterceptor}：直连的调用方（内网脚本、探针、浏览器）要能按状态码程序化判别。
 * 经网关那条走的是 body 码语义，两者分层不冲突；{@code AdminSaTokenExceptionHandler} 也保留 ——
 * 它兜的是服务方法内部 StpUtil 调用抛出的异常，与本处入口拦截是两层。
 *
 * <p>回滚开关只有一处：{@code admin.auth.enabled=false}（默认 true；它只是应急回滚通道，别当"可以先不配"的开关）。
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "admin.auth.enabled", havingValue = "true", matchIfMissing = true)
public class AdminAuthWebConfig {

    /**
     * 白名单四条，各有理由（第 4 条见下）：
     * <ul>
     *   <li>{@code /admin/login}：拿 token 的入口；</li>
     *   <li>{@code /internal/**}：服务间接口，已由 mall-common 的 {@code InternalAuthConfig}
     *       用 {@code X-Mall-Internal-Token} 校验 —— 这里不再叠加登录态（两套凭据同时要求，内部链路很难都满足）；</li>
     *   <li>{@code /actuator/health}：健康探针/编排要用。其余 actuator 端点（info/metrics/loggers/threaddump）
     *       仍要求登录态 —— loggers 还能改日志级别，匿名可写是真实暴露面；若运维采集组件需要读取，
     *       要么给它配 token，要么在这里显式加白名单（不随本项改动顺手放开）。</li>
     *   <li>{@code /error}：必须排除 —— 任何错误都会经容器的 ERROR 分发再进一次 MVC 拦截链，
     *       而那一趟 Sa-Token 上下文未初始化，少了这条，{@code checkLogin} 会抛 SaTokenContextException，
     *       把<b>任意</b> 400/500 放大成 Tomcat HTML 500（type=NaN 的 400 与下游 503 两类都实测过）。
     *       /error 不做登录校验也不泄内容：Boot 默认错误体只含 timestamp/status/error/path（include-message=never）。</li>
     * </ul>
     * {@code /admin/register} 刻意<b>不放</b>：当前 {@code mall.admin.register-enabled=false}（功能关闭），
     * 将来若真开自助注册，这里要同步加进白名单（一行）。
     */
    static final String[] WHITE_LIST = {
            "/admin/login",
            "/internal/**",
            "/actuator/health",
            "/error",
    };

    @Bean
    public WebMvcConfigurer adminAuthMvcConfigurer() {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(new AdminLoginInterceptor())
                        .addPathPatterns("/**")
                        .excludePathPatterns(WHITE_LIST)
                        // 商家面 /merchant/** 由 MerchantAuthInterceptor 用 StpMerchantUtil 独立守护，
                        // 这里必须排除，否则平台拦截器会先把商家令牌当“无后台登录态”拦掉。
                        .excludePathPatterns("/merchant/**");
                // L1e：观测/诊断读口的日志绑 order_id/run_id（审计语义）
                registry.addInterceptor(new OpsLogMdcInterceptor())
                        .addPathPatterns("/ops/observability/**", "/ops/diagnoses/**", "/ops/diagnosis-tickets/**");
            }
        };
    }

    /** 只做 checkLogin；失败直接写响应而不抛给 @ControllerAdvice —— 全局异常处理会把失败包装成 HTTP 200（见类注释）。 */
    static final class AdminLoginInterceptor implements HandlerInterceptor {

        private static final Logger LOGGER = LoggerFactory.getLogger(AdminLoginInterceptor.class);
        private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                throws IOException {
            try {
                StpUtil.checkLogin();
                return true;
            } catch (NotLoginException | SaJwtException e) {
                // 两族异常都是"没带可用的凭据"：NotLoginException = 缺 token/会话失效，
                // SaJwtException = token 是畸形/签名不对的 JWT（JWT-Simple 模式下解析在 checkLogin 之前）。
                // 但如果带的是有效的商家令牌（跨面访问平台接口），按 403 MERCHANT_REALM_FORBIDDEN 拒绝，
                // 让“没登录”与“登录了但不是这个面”可区分；其余仍回真 HTTP 401。
                response.setContentType("application/json;charset=UTF-8");
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                if (com.dev.mall.admin.merchant.account.security.StpMerchantUtil.isLogin()) {
                    LOGGER.warn("商家令牌访问平台接口被拒：path={}", request.getRequestURI());
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.getOutputStream().write(OBJECT_MAPPER.writeValueAsBytes(
                            CommonResult.failed(403L, "MERCHANT_REALM_FORBIDDEN: 平台接口不接受商家令牌", null)));
                    return false;
                }
                LOGGER.warn("后台直连被拒（无/坏登录态）：path={}, ex={}", request.getRequestURI(), e.toString());
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.getOutputStream().write(OBJECT_MAPPER.writeValueAsBytes(
                        CommonResult.failed(ResultCode.UNAUTHORIZED, "缺少后台登录态")));
                return false;
            }
        }
    }
}
