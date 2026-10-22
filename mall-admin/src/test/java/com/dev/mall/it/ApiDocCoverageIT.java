package com.dev.mall.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * admin 接口文档摊平行为的集成测试：{@code GET /v3/api-docs/default}（组名对应 admin
 * {@code application.yml} 里配置的 {@code group: 'default'}）中，查询参数 POJO 经
 * {@code @ParameterObject} 摊平后，各字段应逐个出现在 {@code parameters[].name} 里
 * （缺陷形态：文档里只有一个对象参数，字段不出现）。
 *
 * <p>两处接口分两个用例，防止只修一处时另一处静默回归：
 * /product/list 与 /order/list 各自独立断言。
 *
 * <p>admin 有登录守卫（{@code AdminAuthWebConfig} 拦 {@code /**}，文档口不在白名单），
 * 因此照 {@code ProductUpdateGuardIT} 的做法 {@code @Import(AdminItAuthSeam.class)}
 * 携带真实登录会话访问文档口；匿名访问文档口的行为由专门的测试另行覆盖。
 *
 * <p>调试辅助：每次请求把响应原文写入 {@code target/api-doc-default.json}（该目录在 .gitignore 内）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b241-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class)
class ApiDocCoverageIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
        registry.add("SA_TOKEN_JWT_SECRET", () -> "it-b241-" + UUID.randomUUID());
    }

    private JsonNode doc() throws Exception {
        String body = mockMvc.perform(get("/v3/api-docs/default"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        Files.writeString(Path.of("target", "api-doc-default.json"), body, StandardCharsets.UTF_8);
        return MAPPER.readTree(body);
    }

    private static List<String> paramNames(JsonNode paths, String path) {
        JsonNode op = paths.path(path).path("get");
        assertThat(op.isMissingNode()).as("%s GET 不在文档里，响应源自 target/api-doc-default.json", path).isFalse();
        List<String> names = new ArrayList<>();
        for (JsonNode p : op.path("parameters")) {
            names.add(p.path("name").asText());
        }
        return names;
    }

    @Test
    @DisplayName("批241 J3：admin /product/list 的查询字段已摊平（publishStatus/keyword/productSn 出现在 parameters[].name）")
    void productListFlattensQueryParam() throws Exception {
        List<String> names = paramNames(doc().path("paths"), "/product/list");
        assertThat(names).as("未摊平时 parameters 只有对象参数一个名字、字段不出现；实际=%s", names)
                .contains("publishStatus", "keyword", "productSn");
    }

    @Test
    @DisplayName("批241 J4：同族第二处 /order/list（OmsOrderQueryParam 的字段名出现）")
    void orderListFlattensQueryParam() throws Exception {
        List<String> names = paramNames(doc().path("paths"), "/order/list");
        assertThat(names).as("同族第二处，防只修了 /product/list；实际=%s", names)
                .contains("orderSn", "receiverKeyword", "orderType");
    }
}
