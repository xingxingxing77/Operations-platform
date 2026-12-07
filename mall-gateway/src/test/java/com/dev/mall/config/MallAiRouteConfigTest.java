package com.dev.mall.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 网关 {@code application.yml} 里 mall-ai 两条路由的静态守卫：顺序、匹配式、超时值任何一项被改回单条
 * 或互换，这个测试就红。它不启动 Spring 上下文（不需要 Nacos/Redis），只钉配置事实。
 *
 * <p>路由行为本身由真栈打枪证明（起网关 + 本机桩服务，见 A-P2 验收记录）；这里防的是"改配置时
 * 手一滑把 SSE 放回 {@code /**} 后面"这类回归——那种错不会让任何单测红，只会让长诊断在第 10 秒被掐。
 */
@DisplayName("A-P2 网关 mall-ai 路由拆分（SSE 620 秒 / API 10 秒）")
class MallAiRouteConfigTest {

    @Test
    @DisplayName("SSE 路由排在 API 路由前面，两条的匹配式与超时值固定")
    @SuppressWarnings("unchecked")
    void mallAiRoutesAreSplitAndOrdered() throws Exception {
        Map<String, Object> root;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("application.yml")) {
            assertThat(in).as("application.yml 必须在 classpath 根").isNotNull();
            root = new Yaml().load(in);
        }
        Map<String, Object> spring = (Map<String, Object>) root.get("spring");
        Map<String, Object> cloud = (Map<String, Object>) spring.get("cloud");
        Map<String, Object> gateway = (Map<String, Object>) cloud.get("gateway");
        Map<String, Object> server = (Map<String, Object>) gateway.get("server");
        Map<String, Object> webflux = (Map<String, Object>) server.get("webflux");
        List<Map<String, Object>> routes = (List<Map<String, Object>>) webflux.get("routes");

        List<String> ids = routes.stream().map(r -> (String) r.get("id")).toList();
        assertThat(ids).contains("mall-ai-sse", "mall-ai-api");
        assertThat(ids.indexOf("mall-ai-sse"))
                .as("SSE 必须排在 /mall-ai/** 前面，否则长连接先被 10 秒路由匹配")
                .isLessThan(ids.indexOf("mall-ai-api"));

        Map<String, Object> sse = route(routes, "mall-ai-sse");
        assertThat(sse.get("uri")).isEqualTo("http://127.0.0.1:8000");
        assertThat((List<String>) sse.get("predicates"))
                .containsExactly("Path=/mall-ai/ops/diagnosis/*/events");
        assertThat((List<String>) sse.get("filters")).containsExactly("StripPrefix=1");
        assertThat((Map<String, Object>) sse.get("metadata"))
                .containsEntry("response-timeout", 620000)
                .containsEntry("connect-timeout", 3000);

        Map<String, Object> api = route(routes, "mall-ai-api");
        assertThat(api.get("uri")).isEqualTo("http://127.0.0.1:8000");
        assertThat((List<String>) api.get("predicates")).containsExactly("Path=/mall-ai/**");
        assertThat((List<String>) api.get("filters")).containsExactly("StripPrefix=1");
        assertThat((Map<String, Object>) api.get("metadata"))
                .containsEntry("response-timeout", 10000)
                .containsEntry("connect-timeout", 3000);
    }

    @Test
    @DisplayName("SSE 匹配式只吃一段 runId：/ops/diagnosis/12/events 命中，多一段或没有 runId 都不命中")
    void ssePatternMatchesExactlyOneSegment() {
        PathPattern sse = new PathPatternParser().parse("/mall-ai/ops/diagnosis/*/events");

        assertThat(sse.matches(PathContainer.parsePath("/mall-ai/ops/diagnosis/12/events"))).isTrue();
        assertThat(sse.matches(PathContainer.parsePath("/mall-ai/ops/diagnosis/abc/events"))).isTrue();
        assertThat(sse.matches(PathContainer.parsePath("/mall-ai/ops/diagnosis/12/events/extra"))).isFalse();
        assertThat(sse.matches(PathContainer.parsePath("/mall-ai/ops/diagnosis/events"))).isFalse();
        assertThat(sse.matches(PathContainer.parsePath("/mall-ai/ops/scenarios"))).isFalse();
    }

    private static Map<String, Object> route(List<Map<String, Object>> routes, String id) {
        return routes.stream().filter(r -> id.equals(r.get("id"))).findFirst().orElseThrow();
    }
}
