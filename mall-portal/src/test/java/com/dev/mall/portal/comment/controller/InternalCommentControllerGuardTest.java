package com.dev.mall.portal.comment.controller;

import com.dev.mall.common.security.InternalAuthInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 评论重分析接口的路径契约单测（不启动上下文，默认 {@code mvn -o test} 就能跑）。
 *
 * <p>验证的是路径形状而不是行为：重分析接口会真实调用付费模型，而 mall-portal 对它的唯一保护是
 * 「落在 {@code /internal/} 前缀里，从而被 {@code InternalAuthConfig} 按 {@code X-Mall-Internal-Token} 拦截」
 * 这一条结构事实 —— C 端网关的登录校验覆盖不到直连 {@code :8085} 的那一跳（mall-search 同理）。
 * 因此「端点被挪出 {@code /internal/}」这类问题必须用反射从注解读取路径才能发现；
 * 把路径写成字符串常量的断言，改了注解也照样通过。
 */
class InternalCommentControllerGuardTest {

    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    @Test
    void guardPatternIsTheInternalPrefix() {
        assertEquals("/internal/**", InternalAuthInterceptor.PATH_PATTERN);
    }

    @Test
    void everyMutatingEndpointIsGuardedByTheInternalPrefix() {
        List<String> unguarded = new ArrayList<>();
        List<String> mutating = new ArrayList<>();
        for (Method method : InternalCommentController.class.getDeclaredMethods()) {
            RequestMapping mapping = method.getAnnotation(RequestMapping.class);
            if (mapping == null || !isMutating(mapping)) {
                continue;
            }
            for (String path : fullPaths(mapping)) {
                mutating.add(path);
                if (!MATCHER.match(InternalAuthInterceptor.PATH_PATTERN, path)) {
                    unguarded.add(method.getName() + " -> " + path);
                }
            }
        }
        // 正向对照：只读的 /for-index 不该被算进来，否则下面的断言可能因为「一个都没扫到」而恒真
        assertEquals(1, mutating.size(), "本控制器写端点应恰为 /{id}/reanalyze：" + mutating);
        assertTrue(unguarded.isEmpty(), "这些会花模型钱/写库的端点不在守卫覆盖面内：" + unguarded);
    }

    /** 只有 POST/PUT/DELETE/PATCH 才算写；GET 一律算读。缺 {@code method} 等于接受所有动词，按写处理。 */
    private static boolean isMutating(RequestMapping mapping) {
        RequestMethod[] verbs = mapping.method();
        if (verbs.length == 0) {
            return true;
        }
        return Arrays.stream(verbs).anyMatch(rm -> rm != RequestMethod.GET);
    }

    private static List<String> fullPaths(RequestMapping methodMapping) {
        RequestMapping classMapping = InternalCommentController.class.getAnnotation(RequestMapping.class);
        List<String> prefixes = classMapping == null || classMapping.value().length == 0
                ? List.of("") : Arrays.asList(classMapping.value());
        List<String> suffixes = methodMapping.value().length == 0
                ? List.of("") : Arrays.asList(methodMapping.value());
        List<String> paths = new ArrayList<>();
        for (String prefix : prefixes) {
            for (String suffix : suffixes) {
                paths.add((prefix + suffix).replace("//", "/"));
            }
        }
        return paths;
    }
}
