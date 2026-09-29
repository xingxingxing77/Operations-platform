package com.dev.mall.portal.controller;

import com.dev.mall.common.security.InternalAuthInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 偏好口两个控制器的**路径契约**单测。
 *
 * <p>两条相反的断言各钉一半边界：
 * <ul>
 *   <li>内部口（`/internal/ai/preference`）—— 它带 `memberId` 参数、**不做登录态校验**，
 *       唯一的保护就是 `/internal/` 前缀那道内部凭据 ⇒ 它的每个端点都**必须**在守卫覆盖面内；</li>
 *   <li>会员口（`/member/ai/preference`）—— 身份只从会话取，靠网关的登录段保护 ⇒
 *       它**不该**落进 `/internal/`（落进去就等于"会员要拿内部凭据才能清自己的偏好"）。</li>
 * </ul>
 */
class AiPreferenceGuardTest {

    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    @Test
    void guardPatternIsTheInternalPrefix() {
        assertEquals("/internal/**", InternalAuthInterceptor.PATH_PATTERN);
    }

    @Test
    void everyInternalEndpointIsGuarded() {
        List<String> paths = pathsOf(InternalAiPreferenceController.class);
        // 阳性对照：必须真扫到两个端点，否则下面那句"都在覆盖面内"会恒真
        assertEquals(List.of("/internal/ai/preference", "/internal/ai/preference"), paths);
        for (String path : paths) {
            assertTrue(MATCHER.match(InternalAuthInterceptor.PATH_PATTERN, path),
                    "带 memberId 参数的口不在守卫覆盖面内：" + path);
        }
    }

    @Test
    void memberEndpointsStayOutsideTheInternalPrefix() {
        List<String> paths = pathsOf(MemberAiPreferenceController.class);
        assertEquals(List.of("/member/ai/preference", "/member/ai/preference/clear"), paths);
        for (String path : paths) {
            assertFalse(MATCHER.match(InternalAuthInterceptor.PATH_PATTERN, path),
                    "会员口被挪进 /internal/ ⇒ 会员得拿内部凭据才能读/清自己的偏好：" + path);
        }
    }

    private static List<String> pathsOf(Class<?> controller) {
        RequestMapping classMapping = controller.getAnnotation(RequestMapping.class);
        List<String> prefixes = classMapping == null || classMapping.value().length == 0
                ? List.of("") : Arrays.asList(classMapping.value());
        List<String> paths = new ArrayList<>();
        for (Method method : controller.getDeclaredMethods()) {
            RequestMapping mapping = method.getAnnotation(RequestMapping.class);
            if (mapping == null) {
                continue;
            }
            List<String> suffixes = mapping.value().length == 0
                    ? List.of("") : Arrays.asList(mapping.value());
            for (String prefix : prefixes) {
                for (String suffix : suffixes) {
                    paths.add((prefix + suffix).replace("//", "/"));
                }
            }
        }
        paths.sort(null);          // 🔴 `getDeclaredMethods()` 的顺序由 JVM 定 ⇒ 断列表之前必须先排序，否则会 flake
        return paths;
    }
}
