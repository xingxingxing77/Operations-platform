package com.dev.mall.controller;

import com.dev.mall.common.security.InternalAuthInterceptor;
import com.dev.mall.config.AdminAuthWebConfig;

import org.junit.jupiter.api.Test;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批77-5 · `/ai/**` 两条口的**路径契约**单测（还掉批77-3/批77-4 自认的那笔欠账）。
 *
 * <p>为什么这类断言要写成"从注解读结构"而不是手抄路径字符串：这两条口一条**换票**、一条**落库**，
 * 都不是靠输入校验兜得住的 —— 它们唯一的保护是**结构事实**：
 * ① 落在 {@code AdminAuthWebConfig} 的登录守卫覆盖面内（要后台登录态）；
 * ② ⛔ **不在** {@code /internal/**} 下（那层是服务间凭据，⛔ 不许进浏览器可达面）。
 * 「端点被挪位置」「白名单里多一条」这两类失败，只有读注解与读守卫注册才抓得住。
 *
 * <p>⚠️ 本类只证"**配置层**把这两条路径圈进来了"；"匿名真 401 / 带态真 200"要真 HTTP，属 IT 档
 * （同 {@code AdminCommentAiProxyGuardTest} 的边界）。
 */
class AiEndpointsShapeTest {

    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    /**
     * 🔴 路径**从注解推导**、⛔ 不手抄：手抄的话，谁把控制器挪到 `/internal/ai` 下，这条判据照样绿
     * （它断的还是那个旧字符串）—— 那就成了恒真断言。
     */
    private static final List<String> AI_PATHS =
            postPathsOf(AiTicketController.class, AiMarketingController.class);

    @Test
    void eachAiControllerExposesExactlyOnePostEndpoint() {
        assertEquals(List.of("/ticket"), relativePostPaths(AiTicketController.class));
        assertEquals(List.of("/confirm"), relativePostPaths(AiMarketingController.class));
        // 两条口都该是**光杆**：多一个映射（哪怕是 GET）都说明有人往这条面上加了东西
        assertEquals(1, mappedMethodCount(AiTicketController.class));
        assertEquals(1, mappedMethodCount(AiMarketingController.class));
        // 阳性对照：同一个扫描器在**已知**有写端点的控制器上扫得出来（否则"只扫到一条"可能只是没扫到）
        assertTrue(relativePostPaths(SmsCouponController.class).contains("/create"));
        // 另一条对照：全路径确实是"类前缀 + 方法路径"，别让前缀为空把两条口压成同名
        assertEquals(List.of("/ai/marketing/confirm", "/ai/ticket"), AI_PATHS);
    }

    @Test
    void bothAiPathsAreInsideTheAdminLoginGuardAndNotWhiteListed() {
        // 替身复用同包的 AdminCommentAiProxyGuardTest.SpyRegistry（包级可见）—— ⛔ 不在这里再抄一份
        AdminCommentAiProxyGuardTest.SpyRegistry registry = new AdminCommentAiProxyGuardTest.SpyRegistry();
        new AdminAuthWebConfig().adminAuthMvcConfigurer().addInterceptors(registry);

        assertEquals(1, registry.captured.size(), "后台登录守卫应当只注册一条");
        AdminCommentAiProxyGuardTest.CapturingRegistration guard = registry.captured.get(0);
        for (String path : AI_PATHS) {
            assertTrue(guard.includes.stream().anyMatch(p -> MATCHER.match(p, path)),
                    path + " 必须落在登录守卫的 include 模式内，实际 " + guard.includes);
            assertFalse(guard.excludes.stream().anyMatch(p -> MATCHER.match(p, path)),
                    path + " 不许进白名单，实际 " + guard.excludes);
        }
    }

    @Test
    void neitherAiPathIsUnderTheInternalPrefix() {
        assertEquals("/internal/**", InternalAuthInterceptor.PATH_PATTERN);
        for (String path : AI_PATHS) {
            assertFalse(MATCHER.match(InternalAuthInterceptor.PATH_PATTERN, path),
                    path + " 若落进 /internal/**，浏览器那侧就得拿内部凭据 —— 那是本批明确不许的形状");
        }
    }

    /** 方法级路径（类前缀不算）—— 钉"这个控制器往哪几条子路径上挂了写端点"。 */
    private static List<String> relativePostPaths(Class<?> controller) {
        List<String> paths = new ArrayList<>();
        for (Method method : controller.getDeclaredMethods()) {
            RequestMapping mapping = method.getAnnotation(RequestMapping.class);
            if (mapping == null || !Arrays.asList(mapping.method()).contains(RequestMethod.POST)) {
                continue;
            }
            paths.addAll(List.of(mapping.value()));
        }
        return paths.stream().sorted().toList();
    }

    /** 类前缀 + 方法路径，拼成**真实可达**的那条路径（推导，⛔ 不手抄）。 */
    private static List<String> postPathsOf(Class<?>... controllers) {
        List<String> full = new ArrayList<>();
        for (Class<?> controller : controllers) {
            RequestMapping cls = controller.getAnnotation(RequestMapping.class);
            String prefix = (cls == null || cls.value().length == 0) ? "" : cls.value()[0];
            for (String rel : relativePostPaths(controller)) {
                full.add(prefix + rel);
            }
        }
        return full.stream().sorted().toList();
    }

    /** 一个控制器里**被映射**的方法总数（不限动词）—— 用来钉住"这条面只有那一条口"。 */
    private static int mappedMethodCount(Class<?> controller) {
        int n = 0;
        for (Method method : controller.getDeclaredMethods()) {
            if (method.getAnnotation(RequestMapping.class) != null) {
                n++;
            }
        }
        return n;
    }
}
