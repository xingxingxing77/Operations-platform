package com.dev.mall.search.controller;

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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ES 写侧「在不在守卫覆盖面内」的路径契约单测（不起上下文，随 {@code mvn -o test} 默认可跑）。
 *
 * <p>钉的是形状而不是行为：mall-search 的鉴权只有这一道结构性保证（该服务不扫 {@code com.dev.mall}，
 * 网关 {@code SaTokenConfig} 的登录兜底也管不到直连 {@code :8081} 那一跳），而守卫只认
 * {@link InternalAuthInterceptor#PATH_PATTERN} 前缀。所以「有人把改索引的端点加回 /esProduct 下」
 * 这种失败必须由反射从注解里读路径来抓 —— 手写死路径字符串的断言改了注解也不会红，等于没测。
 */
class EsProductInternalGuardTest {

    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    /** 守卫覆盖面。改这一行意味着守卫语义被扩大（见 InternalAuthInterceptor 注释「新增内部接口只往 /internal/ 放」）。 */
    @Test
    void guardPatternIsTheInternalPrefix() {
        assertEquals("/internal/**", InternalAuthInterceptor.PATH_PATTERN);
    }

    @Test
    void everyIndexMutatingEndpointIsGuarded() {
        List<String> unguarded = new ArrayList<>();
        List<String> mutating = new ArrayList<>();
        for (Class<?> controller : List.of(EsProductController.class, EsProductInternalController.class)) {
            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping mapping = method.getAnnotation(RequestMapping.class);
                if (mapping == null || !isMutating(mapping)) {
                    continue;
                }
                for (String path : fullPaths(controller, mapping)) {
                    mutating.add(path);
                    if (!MATCHER.match(InternalAuthInterceptor.PATH_PATTERN, path)) {
                        unguarded.add(controller.getSimpleName() + "#" + method.getName() + " -> " + path);
                    }
                }
            }
        }
        assertEquals(4, mutating.size(), "写端点应恰为 importAll / delete/{id} / delete/batch / create/{id}：" + mutating);
        assertTrue(unguarded.isEmpty(), "这些会改索引的端点不在守卫覆盖面内：" + unguarded);
    }

    @Test
    void readOnlyEndpointsStayOutsideTheInternalPrefix() {
        for (Method method : EsProductController.class.getDeclaredMethods()) {
            RequestMapping mapping = method.getAnnotation(RequestMapping.class);
            if (mapping == null || isMutating(mapping)) {
                continue;
            }
            for (String path : fullPaths(EsProductController.class, mapping)) {
                assertFalse(MATCHER.match(InternalAuthInterceptor.PATH_PATTERN, path),
                        "读端点被挪进 /internal/ 会让免登录检索变成要内部凭据：" + path);
            }
        }
    }

    /** 只有 POST/PUT/DELETE/PATCH 才算改索引；GET 一律算读。缺 {@code method} 等于接受所有动词，按写处理。 */
    private static boolean isMutating(RequestMapping mapping) {
        RequestMethod[] verbs = mapping.method();
        if (verbs.length == 0) {
            return true;
        }
        return Arrays.stream(verbs).anyMatch(rm -> rm != RequestMethod.GET);
    }

    /** 类级 @RequestMapping 前缀 + 方法级路径，得出对外的完整路径。 */
    private static List<String> fullPaths(Class<?> controller, RequestMapping methodMapping) {
        RequestMapping classMapping = controller.getAnnotation(RequestMapping.class);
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
