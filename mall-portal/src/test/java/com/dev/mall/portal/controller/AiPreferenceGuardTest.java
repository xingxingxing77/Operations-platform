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
 * AI 偏好两个控制器的路径契约单测。
 *
 * <p>两条方向相反的断言各自固定一半边界：
 * <ul>
 *   <li>内部口（{@code /internal/ai/preference}）：带 {@code memberId} 参数、不做登录态校验，
 *       唯一的保护是 {@code /internal/} 前缀上的内部凭据守卫，所以它的每个端点都必须
 *       落在守卫覆盖面内；</li>
 *   <li>会员口（{@code /member/ai/preference}）：身份只从登录会话取，靠网关的登录校验保护，
 *       不应落进 {@code /internal/} —— 落进去就意味着"会员要拿内部凭据才能读或清自己的偏好"。</li>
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
        // 先证明扫描真的生效：必须扫到两个端点，否则下面那句"都在守卫覆盖面内"的断言会恒真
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
        paths.sort(null);          // getDeclaredMethods() 的返回顺序由 JVM 决定，断言列表前必须先排序，否则测试结果不稳定
        return paths;
    }
}
