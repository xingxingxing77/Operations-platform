package com.dev.mall.portal.it;

import cn.hutool.crypto.digest.BCrypt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * P-33：`birthday`（DATE 列）必须被投成**纯日期** `yyyy-MM-dd`，不是带时区的 datetime 串。
 *
 * <p>改前 `/sso/info` 回的是 `"birthday":"1990-05-05T15:00:00.000+00:00"`（DST 年份偏移 +09 ⇒ 连减 8 小时都对不上），
 * 前端 `input[type=date]` 判非法 ⇒ 保存成功后那一格看着被清空。批109 在 `UmsMember.birthday` 上加了
 * `@JsonFormat(pattern="yyyy-MM-dd", timezone="Asia/Shanghai")`（IANA 才认 1986~1991 的夏令时）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b109-placeholder-not-a-secret",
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
class MemberBirthdayShapeIT {

    private static final long MEMBER_ID = 997_551L;
    private static final String USER = "it_bday";
    private static final String PHONE = "19900099751";
    private static final String PASSWORD = "it-bday-" + Long.toHexString(System.nanoTime());
    private static final String TEST_ONLY_JWT_SECRET = "it-b109-" + UUID.randomUUID();
    /** DST 年份：中国 1986~1991 夏令时偏移 +09 ⇒ 固定 GMT+8 会算成 05-05（这条日期专治那个坑） */
    private static final String BIRTHDAY = "1990-05-06";
    private static final Pattern BIRTHDAY_IN_JSON = Pattern.compile("\"birthday\":\"([^\"]*)\"");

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
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
        MallMysqlContainer.update("INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time, birthday, integration, growth, source_type)"
                + " VALUES (" + MEMBER_ID + ", '" + USER + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                + "', '" + USER + "', '" + PHONE + "', 1, NOW(), '" + BIRTHDAY + "', 100, 200, 1)");
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update("DELETE FROM ums_member WHERE id = " + MEMBER_ID);
    }

    private String login() throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", USER).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return m.group(1);
    }

    @Test
    @DisplayName("🔴 /sso/info 的 birthday 是纯日期 yyyy-MM-dd（不是带 tz 的 datetime 串）")
    void birthdaySerializesAsPlainDate() throws Exception {
        String token = login();
        MvcResult r = mockMvc.perform(get("/sso/info").header("Authorization", "Bearer " + token)).andReturn();
        String body = r.getResponse().getContentAsString();
        assertThat(body).as("前置：/sso/info 应 200 且带 birthday").contains("\"code\":200").contains("birthday");

        Matcher m = BIRTHDAY_IN_JSON.matcher(body);
        assertThat(m.find()).as("响应里没有 birthday，响应=%s", body).isTrue();
        String value = m.group(1);
        // 🔴 纯日期：形如 1990-05-06；改前是 1990-05-05T15:00:00.000+00:00（DST 年份偏移 +09 那一档）
        assertThat(value).as("birthday 必须逐字等于库里的日期（DST 年份不许漂）").isEqualTo(BIRTHDAY);
        assertThat(value).as("不许再出现 datetime 串").doesNotContain("T").doesNotContain("+").doesNotContain("Z");
    }
}
