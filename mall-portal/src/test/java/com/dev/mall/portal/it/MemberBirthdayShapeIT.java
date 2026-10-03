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
 * **`/sso/info` 的字段对外形状**两发（同一枚会员夹具，⛔ 不再为一条判据起第三枚 context）：
 *
 * <p>① P-33：`birthday`（DATE 列）必须被投成**纯日期** `yyyy-MM-dd`，不是带时区的 datetime 串。
 * 改前 `/sso/info` 回的是 `"birthday":"1990-05-05T15:00:00.000+00:00"`（DST 年份偏移 +09 ⇒ 连减 8 小时都对不上），
 * 前端 `input[type=date]` 判非法 ⇒ 保存成功后那一格看着被清空。批109 在 `UmsMember.birthday` 上加了
 * `@JsonFormat(pattern="yyyy-MM-dd", timezone="Asia/Shanghai")`（IANA 才认 1986~1991 的夏令时）。
 *
 * <p>② 批130：`phone` 必须**只遮中间四位**（用户 2026-10-03 拍的档，原 `06` §2 C-1 待拍口径结案），
 * 且遮罩只落在展示副本上 —— 判据带库里逐字未变的阳性对照。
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
    private static final Pattern PHONE_IN_JSON = Pattern.compile("\"phone\":\"([^\"]*)\"");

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

    /**
     * 用户 2026-10-03 拍的档：**只遮中间四位**（原 `06` §2 C-1 的待拍口径）。
     *
     * <p>🔴 这条判据的重心在**阳性对照那一句**：遮的必须是「展示副本」，库里那行得逐字没动。
     * 只看响应会漏掉一类真事故 —— 万一哪天有人把遮罩写进 `getCurrentMember()` 或写成回库更新，
     * 响应照样是 `199****9751`（判据① 绿），但注册查重、找回密码按号定位、P-35 注销拿到的都是被打码的串。
     */
    @Test
    @DisplayName("🔴 /sso/info 的手机号只遮中间四位（199****9751），且库里那行逐字未变（阳性对照）")
    void memberPhoneIsMaskedOnDisplayCopyOnly() throws Exception {
        String token = login();
        MvcResult r = mockMvc.perform(get("/sso/info").header("Authorization", "Bearer " + token)).andReturn();
        String body = r.getResponse().getContentAsString();
        assertThat(body).as("前置：/sso/info 应 200 且带 phone").contains("\"code\":200").contains("\"phone\"");

        Matcher m = PHONE_IN_JSON.matcher(body);
        assertThat(m.find()).as("响应里没有 phone，响应=%s", body).isTrue();
        // 11 位手机号：前 3 + 中间 4 遮 + 后 4 ⇒ 与前端 utils/format.ts 的 phoneMask 逐字同形（双遮幂等）
        assertThat(m.group(1)).as("中间四位必须被遮、前后段必须留着").isEqualTo("199****9751");
        // 🔴 完整号不许出现在响应的**任何**位置（只断 first 那格会漏掉它出现在 username/nickname 里的形状）
        assertThat(body).as("整份响应里不许再出现完整手机号").doesNotContain(PHONE);

        // 阳性对照：遮的只是本次反序列化出来的副本 ⇒ 库里逐字未变
        assertThat(MallMysqlContainer.scalarString("SELECT phone FROM ums_member WHERE id = " + MEMBER_ID))
                .as("🔴 展示遮罩不许落到库上（落下去注册查重/按号找回/P-35 注销全拿被打码的串）")
                .isEqualTo(PHONE);
    }
}
