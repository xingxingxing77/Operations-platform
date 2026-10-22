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
 * 验证 {@code /sso/info} 返回字段的对外形状。两个用例共用同一枚会员夹具、同一个 Spring 上下文。
 *
 * <p>birthday（DATE 列）必须序列化成纯日期 {@code yyyy-MM-dd}，不能是带时区的 datetime 串。
 * 修复前接口返回的是 {@code "birthday":"1990-05-05T15:00:00.000+00:00"}（夏令时年份下时区偏移错乱，
 * 连减 8 小时都对不上），前端 {@code input[type=date]} 会判为非法日期，保存成功后该输入框看起来像被清空。
 * 修复方式是在 {@code UmsMember.birthday} 上加
 * {@code @JsonFormat(pattern="yyyy-MM-dd", timezone="Asia/Shanghai")}（必须用 IANA 时区名才认 1986~1991 的夏令时）。
 *
 * <p>phone 必须只遮中间四位，且遮罩只允许落在展示副本上 —— 用例会同时断言库里的号码逐字未变（见下）。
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
    /** 故意选中国夏令时年份（1986~1991，偏移 +9）：固定 GMT+8 解析会把日期算错一天，这条日期专测该坑 */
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
        // 纯日期应形如 1990-05-06；修复前是 1990-05-05T15:00:00.000+00:00（夏令时年份下时区换算错乱）
        assertThat(value).as("birthday 必须逐字等于库里的日期（DST 年份不许漂）").isEqualTo(BIRTHDAY);
        assertThat(value).as("不许再出现 datetime 串").doesNotContain("T").doesNotContain("+").doesNotContain("Z");
    }

    /**
     * 手机号遮罩规则：只遮中间四位。
     *
     * <p>本用例的重心在最后那句库内校验：遮的必须是「展示副本」，数据库里那一行必须逐字未动。
     * 只看响应会漏掉一类真实事故 —— 万一有人把遮罩写进 {@code getCurrentMember()} 或改成回库更新，
     * 响应照样是 {@code 199****9751}（前一条用例照样通过），但注册查重、按手机号找回密码、
     * 注销流程拿到的都是被打码的串。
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
        // 完整手机号不许出现在响应的任何位置（只断 phone 那一格会漏掉它出现在 username/nickname 里的情况）
        assertThat(body).as("整份响应里不许再出现完整手机号").doesNotContain(PHONE);

        // 正向校验：遮罩只作用于本次反序列化出来的展示副本，库里的原始号码必须逐字未变
        assertThat(MallMysqlContainer.scalarString("SELECT phone FROM ums_member WHERE id = " + MEMBER_ID))
                .as("🔴 展示遮罩不许落到库上（落下去注册查重/按号找回/P-35 注销全拿被打码的串）")
                .isEqualTo(PHONE);
    }
}
