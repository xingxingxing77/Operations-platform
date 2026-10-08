package com.dev.mall.portal.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批241（接口文档线-甲）· portal 文档结构判据：{@code GET /v3/api-docs/mall-portal} 的 {@code paths}
 * 必须覆盖子包控制器（批241 把 {@code packages-to-scan} 从单个 {@code …portal.controller}
 * 提到 {@code com.dev.mall.portal}），且 controller 包内的既有口不许被挤出去（J2 阳性对照）。
 *
 * <p>🔴 子包断言与阳性对照刻意分成<b>两个方法</b>：变异 M1（把 {@code packages-to-scan} 改回单包）
 * 要求「子包那条红、对照仍绿」—— 放同一个方法里，第一条断言红了后面的对照就跑不到。
 *
 * <p>证据落盘：响应原文写 {@code target/api-doc-mall-portal.json}（在 .gitignore 内），
 * 复核断言之外的内容直接读它。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b241-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
})
@AutoConfigureMockMvc
class ApiDocGroupIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.start();
        registry.add("spring.datasource.url", MallMysqlContainer::jdbcUrl);
        registry.add("spring.datasource.username", MallMysqlContainer::username);
        registry.add("spring.datasource.password", MallMysqlContainer::password);
        registry.add("spring.data.redis.host", PortalItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(PortalItMiddleware.redisPort()));
        registry.add("spring.rabbitmq.host", PortalItMiddleware::rabbitHost);
        registry.add("spring.rabbitmq.port", () -> String.valueOf(PortalItMiddleware.rabbitPort()));
        registry.add("spring.rabbitmq.username", PortalItMiddleware::rabbitUsername);
        registry.add("spring.rabbitmq.password", PortalItMiddleware::rabbitPassword);
        registry.add("spring.rabbitmq.virtual-host", () -> "/");
        registry.add("SA_TOKEN_JWT_SECRET", () -> "it-b241-" + UUID.randomUUID());
    }

    private JsonNode doc() throws Exception {
        String body = mockMvc.perform(get("/v3/api-docs/mall-portal"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        Files.writeString(Path.of("target", "api-doc-mall-portal.json"), body, StandardCharsets.UTF_8);
        return MAPPER.readTree(body);
    }

    @Test
    @DisplayName("批241 J1：portal 文档覆盖子包三枚控制器（/seckill/sessions、/seckill/mine、/member/ai/ticket）")
    void portalDocCoversSubpackageControllers() throws Exception {
        JsonNode paths = doc().path("paths");
        assertThat(paths.size()).as("paths 为空说明文档端点或装配有问题，响应=%s", paths).isPositive();
        assertThat(paths.has("/seckill/sessions")).as("SeckillController 应随 packages-to-scan=com.dev.mall.portal 进文档").isTrue();
        assertThat(paths.has("/seckill/mine")).isTrue();
        assertThat(paths.has("/member/ai/ticket")).as("AiTicketController（portal/ai 子包）应进文档").isTrue();
    }

    @Test
    @DisplayName("批241 J2 阳性对照：同一份解析里 controller 包内的既有口仍在（/cart/list、/comment/list/{productId}）")
    void portalDocStillCoversControllerPackage() throws Exception {
        JsonNode paths = doc().path("paths");
        assertThat(paths.has("/cart/list")).as("改扫描包不许把已交付的口挤出去").isTrue();
        assertThat(paths.has("/comment/list/{productId}")).isTrue();
    }
}
