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
 * 校验 mall-portal 的 OpenAPI 文档（{@code GET /v3/api-docs/mall-portal}）覆盖了哪些控制器。
 *
 * <p>springdoc 的 {@code packages-to-scan} 配置为 {@code com.dev.mall.portal}（整个 portal 模块，
 * 此前只扫 {@code …portal.controller} 单包），因此子包里的控制器也必须出现在文档的 {@code paths}
 * 中；同时 controller 包内的既有接口必须仍在——调整扫描范围时不得把已交付的接口挤出去。
 *
 * <p>子包断言与既有接口对照刻意分成两个方法：若合并进同一个方法，第一条断言失败后 JUnit
 * 直接中止该方法，后面的对照断言不会执行，就无法区分「只有子包缺了」与「对照也坏了」。
 *
 * <p>每次请求会把响应原文写入 {@code target/api-doc-mall-portal.json}（已在 .gitignore 内），
 * 需要复核断言之外的内容时直接读该文件。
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
