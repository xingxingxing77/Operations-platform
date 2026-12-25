package com.dev.mall.admin.comment.controller;

import com.dev.mall.admin.comment.controller.AdminCommentController;

import com.dev.mall.common.security.InternalAuthInterceptor;
import com.dev.mall.admin.auth.config.AdminAuthWebConfig;
import org.junit.jupiter.api.Test;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 后台重分析代理（{@code POST /comment/{id}/ai-reanalyze}）的路径契约单测。
 *
 * <p>验证的是结构而不是运行行为，理由与 portal 侧 {@code InternalCommentControllerGuardTest} 相同：
 * 这条接口会真的消耗模型调用费用，而它仅有的两道保护都是结构事实 ——
 * ① 落在 {@code AdminAuthWebConfig} 的守卫覆盖面内（需要后台登录态）；② 不在 {@code /internal/**} 前缀下。
 * 「端点被挪位置」「白名单里多一条」这两类失败只有从注解读结构才抓得住；手写死路径字符串的断言在注解改动后不会失败。
 *
 * <p>守卫那半不是手抄 {@code "/**"}：这里用一个记录型 {@code InterceptorRegistry} 替身接住
 * {@code AdminAuthWebConfig} 真正注册进去的模式（Spring 6.0 的 {@code InterceptorRegistration} 不暴露
 * 读取模式的方法，所以走替身而不是反射），守卫覆盖面一改测试当场失败。
 *
 * <p>本类只验证「配置层把这条路径圈进来了」；「匿名请求真 401 / 带登录态真 200」由
 * {@code CommentAiListAndProxyIT} 用真 HTTP 验证（那条要起中间件，属集成测试档）。
 */
class AdminCommentAiProxyGuardTest {

    private static final AntPathMatcher MATCHER = new AntPathMatcher();
    private static final String PROXY_PATH = "/comment/997301/ai-reanalyze";
    /**
     * 本控制器上会改数据或消耗模型费用的全部接口（共三条）。从"两条"扩到"三条"不是放宽断言：
     * 这道守卫的用途恰恰是"新增写口必须在这里登记一次"，每新增一条就要同步改一次期望值。
     * 不许改成 containsAll / size 之类松散比较（那等于把守卫拆掉：下一个接口悄悄加进来也不会有测试失败）。
     */
    private static final List<String> MUTATING_PATHS = List.of(
            PROXY_PATH,
            "/comment/997301/ai-reply-suggestion",
            "/comment/997301/status");

    @Test
    void mutatingEndpointsAreExactlyTheThreeKnownOnes() {
        List<String> mutating = new ArrayList<>();
        for (Method method : AdminCommentController.class.getDeclaredMethods()) {
            RequestMapping mapping = method.getAnnotation(RequestMapping.class);
            if (mapping == null || !isMutating(mapping)) {
                continue;
            }
            mutating.addAll(List.of(mapping.value()));
        }
        // 正向校验：GET /list 与 GET /ai-aspect 不算写，一条都没被扫进来（否则这条断言可能因"扫不到"恒真）
        assertEquals(List.of("/{id}/ai-reanalyze", "/{id}/ai-reply-suggestion", "/{id}/status"),
                mutating.stream().sorted().toList(),
                "本控制器写端点应恰为这三条（新增要在这里登记一次）：" + mutating);
    }

    @Test
    void proxyIsGuardedByTheAdminLoginInterceptor() {
        SpyRegistry registry = new SpyRegistry();
        new AdminAuthWebConfig().adminAuthMvcConfigurer().addInterceptors(registry);

        // 登录守卫（config 包的包级类，这里按类名认）必须恰好一条且盖住全部写口；
        // 其余拦截器允许共存（如 L1e 的 OpsLogMdcInterceptor 只做日志 MDC，不做鉴权），
        // 但不许出现第二条同名守卫或漏掉唯一那条
        CapturingRegistration guard = loginGuardOf(registry);
        for (String path : MUTATING_PATHS) {
            assertTrue(guard.includes.stream().anyMatch(p -> MATCHER.match(p, path)),
                    path + " 必须落在登录守卫的 include 模式内，实际 " + guard.includes);
            assertFalse(guard.excludes.stream().anyMatch(p -> MATCHER.match(p, path)),
                    path + " 不许进白名单，实际 " + guard.excludes);
        }
    }

    /** 从替身注册表里挑出那条登录守卫；恰好一条，多/少都是事故（少 = 有人删了守卫，多 = 有人复制了一份）。 */
    static CapturingRegistration loginGuardOf(SpyRegistry registry) {
        List<CapturingRegistration> guards = registry.captured.stream()
                .filter(r -> "AdminLoginInterceptor".equals(r.interceptor.getClass().getSimpleName()))
                .toList();
        assertThat(guards).as("登录守卫（AdminLoginInterceptor）应当只注册一条").hasSize(1);
        return guards.get(0);
    }

    @Test
    void proxyMustNotBeUnderTheInternalPrefix() {
        assertEquals("/internal/**", InternalAuthInterceptor.PATH_PATTERN);
        for (String path : MUTATING_PATHS) {
            assertFalse(MATCHER.match(InternalAuthInterceptor.PATH_PATTERN, path),
                    path + " 若落进 /internal/**，浏览器那侧就得拿内部凭据 —— 那是本批明确不许的形状");
        }
    }

    /** 只有 POST/PUT/DELETE/PATCH 才算写；GET/HEAD 算读。缺 {@code method} 等于接受所有动词，按写处理。 */
    private static boolean isMutating(RequestMapping mapping) {
        RequestMethod[] verbs = mapping.method();
        if (verbs.length == 0) {
            return true;
        }
        return Arrays.stream(verbs).anyMatch(v -> v != RequestMethod.GET && v != RequestMethod.HEAD);
    }

    /** 接住 {@code addInterceptor} 返回的注册对象（Spring 6.0 不暴露读 include/exclude 的方法）。 */
    static final class SpyRegistry extends InterceptorRegistry {

        final List<CapturingRegistration> captured = new ArrayList<>();

        @Override
        public InterceptorRegistration addInterceptor(HandlerInterceptor interceptor) {
            CapturingRegistration registration = new CapturingRegistration(interceptor);
            captured.add(registration);
            return registration;
        }
    }

    /** 只记录被注册进来的模式，其余行为沿用父类。 */
    static final class CapturingRegistration extends InterceptorRegistration {

        final List<String> includes = new ArrayList<>();
        final List<String> excludes = new ArrayList<>();
        /** 注册进来的拦截器本体：登录守卫是 config 包的包级类，判据按类名认（见 loginGuardOf） */
        final HandlerInterceptor interceptor;

        CapturingRegistration(HandlerInterceptor interceptor) {
            super(interceptor);
            this.interceptor = interceptor;
        }

        @Override
        public InterceptorRegistration addPathPatterns(String... patterns) {
            includes.addAll(List.of(patterns));
            return this;
        }

        @Override
        public InterceptorRegistration excludePathPatterns(String... patterns) {
            excludes.addAll(List.of(patterns));
            return this;
        }
    }
}
