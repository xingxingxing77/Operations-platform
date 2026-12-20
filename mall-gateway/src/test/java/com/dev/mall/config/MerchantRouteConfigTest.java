package com.dev.mall.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 网关 B-MT1 商家路由与白名单的静态守卫：路由顺序、RewritePath/StripPrefix 与登录白名单任何一项被改回，
 * 这个测试就红；不需要启动 Spring 上下文。
 */
@DisplayName("B-MT1 网关商家路由（/mall-merchant + /mall-admin/merchant）")
class MerchantRouteConfigTest {

    @Test
    @DisplayName("商家管理路由排在 /mall-admin/** 之前，商家面路由 StripPrefix=1，登录口进白名单")
    @SuppressWarnings("unchecked")
    void merchantRoutesAndWhitelistAreFixed() throws Exception {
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
        assertThat(ids).contains("mall-admin-merchant", "mall-merchant", "mall-admin");
        assertThat(ids.indexOf("mall-admin-merchant"))
                .as("/mall-admin/merchant/** 必须排在 /mall-admin/** 之前，否则先被通用路由接走")
                .isLessThan(ids.indexOf("mall-admin"));

        Map<String, Object> adminMerchant = route(routes, "mall-admin-merchant");
        assertThat(adminMerchant.get("uri")).isEqualTo("lb://mall-admin");
        assertThat((List<String>) adminMerchant.get("predicates")).containsExactly("Path=/mall-admin/merchant/**");
        assertThat((List<String>) adminMerchant.get("filters"))
                .containsExactly("RewritePath=/mall-admin/merchant/(?<rest>.*), /admin/merchant/$\\{rest}");

        Map<String, Object> merchant = route(routes, "mall-merchant");
        assertThat(merchant.get("uri")).isEqualTo("lb://mall-admin");
        assertThat((List<String>) merchant.get("predicates")).containsExactly("Path=/mall-merchant/**");
        assertThat((List<String>) merchant.get("filters")).containsExactly("StripPrefix=1");

        Map<String, Object> secure = (Map<String, Object>) root.get("secure");
        Map<String, Object> ignore = (Map<String, Object>) secure.get("ignore");
        List<String> urls = (List<String>) ignore.get("urls");
        assertThat(urls).contains("/mall-merchant/merchant/login");
        assertThat(urls).contains("/mall-merchant/merchant/register");
    }

    private static Map<String, Object> route(List<Map<String, Object>> routes, String id) {
        return routes.stream().filter(r -> id.equals(r.get("id"))).findFirst().orElseThrow();
    }
}
