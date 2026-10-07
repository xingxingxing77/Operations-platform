package com.dev.mall.config;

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
 * 后台登录守卫（T-13 代码面落地；纸面件 docs/backend/admin-auth-change-order.md，实施批28）。
 *
 * <p>背景：mall-admin 直连端口此前没有任何登录校验 —— 经网关 :8201 那条由 mall-gateway 的
 * SaTokenConfig 守（{@code /mall-admin/** ⇒ StpUtil.checkLogin()}），而直连这条路匿名可调全部业务口，
 * D52 代价①（{@code DELETE /sku/delete/{pid}/{skuId}} 匿名可写）就是这么暴露的。
 * 本类把「后台登录态」这道门补到服务自身；网关的白名单与路由不动。
 *
 * <p>失败体 = <b>真 HTTP 401</b> + CommonResult JSON，形状照 mall-common 的
 * {@code InternalAuthInterceptor}：直连的调用方（内网脚本、探针、浏览器）要能按状态码程序化判别。
 * 经网关那条走的是 body 码口径，两者分层不冲突；{@code AdminSaTokenExceptionHandler} 也保留 ——
 * 它兜的是服务方法内部 StpUtil 调用抛出的异常，与本处入口拦截是两层。
 *
 * <p>回滚 = 一处：{@code admin.auth.enabled=false}（默认 true；它只是回滚通道，别当"可以先不配"的开关）。
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "admin.auth.enabled", havingValue = "true", matchIfMissing = true)
public class AdminAuthWebConfig {

    /**
     * 白名单四条，各有理由（第 4 条见下）：
     * <ul>
     *   <li>{@code /admin/login}：拿 token 的那一发；</li>
     *   <li>{@code /internal/**}：服务间口，已由 mall-common 的 {@code InternalAuthConfig}
     *       用 {@code X-Mall-Internal-Token} 守 —— 这里不再叠加登录态（两套凭据打架会让内部链路看运气谁能过）；</li>
     *   <li>{@code /actuator/health}：探针/编排要用。🔴 其余 actuator 端点（info/metrics/loggers/threaddump）
     *       收口后需要登录态 —— loggers 还能改日志级别，匿名可写是真实暴露面；若 Boot Admin 采集要用，
     *       要么给采集带 token，要么在这里显式加白名单（登记在批28 交付说明里，未擅自放开）。</li>
     *   <li>{@code /error}：🔴 **必须排除**（批231）—— 任何错误都会经容器的 ERROR 分发再进一次 MVC 拦截链，
     *       而那一趟 Sa-Token 上下文未初始化 ⇒ 少了这条，{@code checkLogin} 抛 SaTokenContextException，
     *       把<b>任意</b> 400/500 放大成 Tomcat HTML 500（批88 实测：type=NaN 的 400 与 feign 503 两例；
     *       机制栈见 logs/2026-10-07-批231-错误分发与守卫白名单.md）。/error 不做登录校验也不泄内容：
     *       Boot 默认错误体只含 timestamp/status/error/path（include-message=never）。</li>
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
                        .excludePathPatterns(WHITE_LIST);
            }
        };
    }

    /** 执行体只做 checkLogin；失败直接写响应，不给 @ControllerAdvice 接（那条会变 HTTP 200，见类注释）。 */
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
                // 都要回 401 而不是让它们冒到 @ControllerAdvice 变 500 —— 判据 2 钉的就是这条。
                LOGGER.warn("后台直连被拒（无/坏登录态）：path={}, ex={}", request.getRequestURI(), e.toString());
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType("application/json;charset=UTF-8");
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.getOutputStream().write(OBJECT_MAPPER.writeValueAsBytes(
                        CommonResult.failed(ResultCode.UNAUTHORIZED, "缺少后台登录态")));
                return false;
            }
        }
    }
}