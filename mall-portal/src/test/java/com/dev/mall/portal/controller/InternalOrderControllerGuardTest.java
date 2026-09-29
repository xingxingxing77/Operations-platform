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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A3 订单只读口的**路径契约**单测（不起上下文，随 {@code mvn -o test} 默认可跑）。
 *
 * <p>与 `InternalCommentControllerGuardTest` 的差别只在一点：那个控制器带**写**端点，所以只钉"写端点必须在
 * `/internal/` 内"；这个口**全是读**、但读的是**别的会员的订单**（`memberId` 是入参）—— 于是判据得更严：
 * **本控制器的每一个端点都必须落在 `/internal/` 里**，一条都不许漏。
 * 它唯一的保护就是那道内部凭据（`InternalAuthConfig` 按前缀挂），直连 `:8085` 那一跳没有别的门。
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
        // 阳性对照：必须真扫到端点（否则"一条都没扫到"会让上面那句恒真）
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
