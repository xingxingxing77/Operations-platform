package com.dev.mall.portal.ops.controller;

import com.dev.mall.common.security.InternalAuthInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 订单内部只读接口的路径契约测试：不起 Spring 上下文，随默认单元测试一起跑。
 *
 * <p>与 {@code InternalCommentControllerGuardTest} 的差别只在一点：那个控制器带写端点，所以只断言"写端点必须在
 * {@code /internal/} 内"；这个接口的端点全是读、但读的是别的会员的订单（{@code memberId} 是入参），
 * 因此要求更严：本控制器的每一个端点都必须落在 {@code /internal/} 里，一条都不许漏。
 * 它唯一的保护就是那道内部令牌校验（{@code InternalAuthConfig} 按前缀挂载），直连 {@code :8085} 那一跳没有别的门。
 */
class InternalOrderControllerGuardTest {

    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    @Test
    void guardPatternIsTheInternalPrefix() {
        assertEquals("/internal/**", InternalAuthInterceptor.PATH_PATTERN);
    }

    @Test
    void everyEndpointOfTheOrderProbeIsGuarded() {
        List<String> unguarded = new ArrayList<>();
        List<String> all = new ArrayList<>();
        for (Method method : InternalOrderController.class.getDeclaredMethods()) {
            RequestMapping mapping = method.getAnnotation(RequestMapping.class);
            if (mapping == null) {
                continue;
            }
            for (String path : fullPaths(mapping)) {
                all.add(path);
                if (!MATCHER.match(InternalAuthInterceptor.PATH_PATTERN, path)) {
                    unguarded.add(method.getName() + " -> " + path);
                }
            }
        }
        // 先证明反射真扫到了端点：一条都没扫到的话，上面那句匹配断言会恒真
        assertEquals(List.of("/internal/order/query"), all, "本控制器应恰有一个端点：" + all);
        assertTrue(unguarded.isEmpty(), "这些能读别人订单的端点不在守卫覆盖面内：" + unguarded);
    }

    private static List<String> fullPaths(RequestMapping methodMapping) {
        RequestMapping classMapping = InternalOrderController.class.getAnnotation(RequestMapping.class);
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
