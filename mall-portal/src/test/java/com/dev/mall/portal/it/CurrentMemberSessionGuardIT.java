package com.dev.mall.portal.it;

import cn.dev33.satoken.session.SaSession;
import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.portal.util.StpMemberUtil;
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
 * {@code getCurrentMember()} 在"票仍有效、但会话里没有 memberInfo"时不得抛裸 NPE 的集成测试。
 *
 * <p>该路径原先直接抛 NullPointerException，对外表现为 HTTP 500 + Boot 默认错误体（响应里没有 code 字段）；
 * 修复后抛 {@code NotLoginException}，由 {@code PortalSaTokenExceptionHandler} 统一转成
 * HTTP 200 + code:401。触发方式：先真实登录拿到有效票，再把该会员会话里的 memberInfo 删掉
 * （会话本身还在，票也未过期），然后用同一张票再请求 {@code /sso/info}。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b104-placeholder-not-a-secret",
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
class CurrentMemberSessionGuardIT {

    private static final long MEMBER_A = 997_541L;
    private static final String USER_A = "it_cmguard";
    private static final String PHONE_A = "19900099741";
    private static final String PASSWORD = "it-cm-" + Long.toHexString(System.nanoTime());
    private static final String TEST_ONLY_JWT_SECRET = "it-b104-" + UUID.randomUUID();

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
        MallMysqlContainer.update("INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time, integration, growth, source_type)"
                + " VALUES (" + MEMBER_A + ", '" + USER_A + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                + "', '" + USER_A + "', '" + PHONE_A + "', 1, NOW(), 100, 200, 1)");
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update("DELETE FROM ums_member WHERE id = " + MEMBER_A);
    }

    private String login() throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", USER_A).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return m.group(1);
    }

    private MvcResult info(String token) throws Exception {
        return mockMvc.perform(get("/sso/info").header("Authorization", "Bearer " + token)).andReturn();
    }

    private static String codeOf(MvcResult r) throws Exception {
        String body = r.getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(body);
        return m.find() ? m.group(1) : "NO-CODE:" + body;
    }

    @Test
    @DisplayName("🔴 会话缺 memberInfo（票有效）⇒ HTTP 200 + code:401，不是 HTTP 500")
    void sessionMissingMemberInfoGives401Not500() throws Exception {
        String token = login();
        // 前置自证：会话正常时 /sso/info 返回 200，证明登录与请求本身没有问题
        assertThat(codeOf(info(token))).as("登录后 /sso/info 应先 200").isEqualTo("200");

        // 构造故障前置：把会话里的 memberInfo 删掉（会话仍在、票仍有效）
        SaSession session = StpMemberUtil.getSessionByLoginId(MEMBER_A);
        assertThat(session).as("登录后该会员的会话应在").isNotNull();
        session.delete(AuthConstant.STP_MEMBER_INFO);

        // 用同一张票再请求：修复前这里是 HTTP 500 + Boot 默认错误体，修复后是 200 + code:401
        MvcResult r = info(token);
        assertThat(r.getResponse().getStatus()).as("改前这里是 HTTP 500").isEqualTo(200);
        assertThat(codeOf(r)).as("改后应归到未登录口径").isEqualTo("401");
    }

    @Test
    @DisplayName("阳性对照：会话完好 ⇒ 照旧 200 且带会员信息（守卫不能把正常路径挡死）")
    void intactSessionStillReturnsMember() throws Exception {
        String token = login();
        MvcResult r = info(token);
        assertThat(codeOf(r)).isEqualTo("200");
        assertThat(r.getResponse().getContentAsString()).contains(USER_A);
    }
}
