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
 * {@code /ai/**} 两条 POST 端点（AI 换票、AI 营销确认）的路径契约单测。
 *
 * <p>为什么断言写成「从注解读取结构」而不是手抄路径字符串：这两个端点一个换票、一个落库，
 * 都不靠输入校验兜底，唯一的保护是结构事实：
 * ① 落在 {@code AdminAuthWebConfig} 的登录守卫覆盖范围内（需要后台登录态）；
 * ② 不在 {@code /internal/**} 下（那一层走服务间内部凭据，不允许出现在浏览器可达面上）。
 * 「端点被挪位置」「白名单里多一条」这两类回归，只有读注解与读守卫注册才抓得住。
 *
 * <p>本类只验证配置层把这两条路径圈进来了；「匿名请求真 401 / 带登录态真 200」需要真 HTTP 调用，
 * 由集成测试覆盖（与 {@code AdminCommentAiProxyGuardTest} 同一边界）。
 */
class AiEndpointsShapeTest {

    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    /**
     * 路径从注解推导、不手抄：手抄的话，控制器被挪到 /internal/ai 下这条测试照样通过
     * （它断的还是那个旧字符串），就成了恒真断言。
     */
    private static final List<String> AI_PATHS =
            postPathsOf(AiTicketController.class, AiMarketingController.class);

    @Test
    void eachAiControllerExposesExactlyOnePostEndpoint() {
        assertEquals(List.of("/ticket"), relativePostPaths(AiTicketController.class));
        assertEquals(List.of("/confirm"), relativePostPaths(AiMarketingController.class));
        // 两个控制器都应是光杆：多出一个映射（哪怕是 GET）都说明有人往这条面上加了端点
        assertEquals(1, mappedMethodCount(AiTicketController.class));
        assertEquals(1, mappedMethodCount(AiMarketingController.class));
        // 正向对照：同一个扫描器在已知有写端点的控制器上能扫出结果（否则「只扫到一条」可能只是没扫到）
        assertTrue(relativePostPaths(SmsCouponController.class).contains("/create"));
        // 另一条对照：全路径确实按「类前缀 + 方法路径」拼接，别让前缀为空把两条路径压成同名
        assertEquals(List.of("/ai/marketing/confirm", "/ai/ticket"), AI_PATHS);
    }

    @Test
    void bothAiPathsAreInsideTheAdminLoginGuardAndNotWhiteListed() {
        // 替身复用同包 AdminCommentAiProxyGuardTest.SpyRegistry（包级可见），不在这里再抄一份
        AdminCommentAiProxyGuardTest.SpyRegistry registry = new AdminCommentAiProxyGuardTest.SpyRegistry();
        new AdminAuthWebConfig().adminAuthMvcConfigurer().addInterceptors(registry);

        // 登录守卫按类名认、恰好一条（L1e 起允许非鉴权拦截器共存，如 OpsLogMdcInterceptor）
        AdminCommentAiProxyGuardTest.CapturingRegistration guard =
                AdminCommentAiProxyGuardTest.loginGuardOf(registry);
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

    /** 方法级路径（不含类前缀），列出该控制器挂了 POST 写端点的子路径。 */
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

    /** 类前缀 + 方法路径，拼出实际可访问的完整路径（从注解推导，不手抄）。 */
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

    /** 控制器内被 {@code @RequestMapping} 映射的方法总数（不限 HTTP 动词），用于钉住该入口只有一条端点。 */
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
