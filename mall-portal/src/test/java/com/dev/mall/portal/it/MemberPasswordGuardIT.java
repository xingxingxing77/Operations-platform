package com.dev.mall.portal.it;

import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.portal.util.StpMemberUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 会员密码安全守卫：改密成功后旧会话作废、改密只认会话身份（不认请求体自报的 telephone/memberId）、
 * 密码散列不回显给前端、登录失败响应不区分"账号不存在"与"密码错误"（防用户名枚举）。
 *
 * <p>夹具：每个用例自建两行测试会员（固定 ID 997401/997402），口令在运行期随机生成，不是任何真实凭据。
 *
 * <p>断言读的是响应体里的业务码而非 HTTP 状态码：portal 自身没有登录拦截器
 * （真正的 401 守卫只在 mall-admin 实现），未登录请求由 {@code PortalSaTokenExceptionHandler}
 * 兜底，返回的是 HTTP 200 + body {@code code:401}。唯一例外是旧改密入口那条，要确认 404/405。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b29-placeholder-not-a-secret",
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
class MemberPasswordGuardIT {

    private static final long MEMBER_A = 997_401L;
    private static final long MEMBER_B = 997_402L;
    private static final String USER_A = "it_pwd_a";
    private static final String USER_B = "it_pwd_b";
    private static final String PHONE_A = "19900099741";
    private static final String PHONE_B = "19900099742";
    /** 口令只活在本进程的夹具行与日志里，不是任何环境的凭据 */
    private static final String OLD_PASSWORD = "it-old-" + Long.toHexString(System.nanoTime());
    private static final String NEW_PASSWORD = "it-new-" + Long.toHexString(System.nanoTime());
    private static final String TEST_ONLY_JWT_SECRET = "it-b29-" + UUID.randomUUID();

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
    void fixtures() throws Exception {
        removeFixtures();
        MallMysqlContainer.update(
                memberSql(MEMBER_A, USER_A, PHONE_A),
                memberSql(MEMBER_B, USER_B, PHONE_B));
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update("DELETE FROM ums_member WHERE id IN (" + MEMBER_A + "," + MEMBER_B + ")");
    }

    private static String memberSql(long id, String username, String phone) throws Exception {
        return "INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time)"
                + " VALUES (" + id + ", '" + username + "', '" + BCrypt.hashpw(OLD_PASSWORD, BCrypt.gensalt())
                + "', '" + username + "', '" + phone + "', 1, NOW())";
    }

    /** 库里的散列用裸 JDBC 直读，断言不经过被测的 MyBatis 映射（与 {@link MallMysqlContainer#update} 同一做法） */
    private static String storedHash(long memberId) throws Exception {
        try (Connection c = MallMysqlContainer.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT password FROM ums_member WHERE id=" + memberId)) {
            assertThat(rs.next()).as("夹具会员 %s 不在了", memberId).isTrue();
            return rs.getString(1);
        }
    }

    private String login(String username) throws Exception {
        return login(username, OLD_PASSWORD);
    }

    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", username).param("password", password))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return m.group(1);
    }

    /** /sso/info 的 body 码：活会话=200，会话被作废=401（HTTP 状态两种都是 200） */
    private int infoCodeOf(String token) throws Exception {
        String body = mockMvc.perform(get("/sso/info").header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(body);
        assertThat(m.find()).as("/sso/info 没回 CommonResult 形状，响应=%s", body).isTrue();
        return Integer.parseInt(m.group(1));
    }

    private MvcResult update(String token, String json) throws Exception {
        return mockMvc.perform(post("/sso/password/update")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andReturn();
    }

    private static String codeOf(MvcResult r) throws Exception {
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(r.getResponse().getContentAsString());
        return m.find() ? m.group(1) : "NO-CODE:" + r.getResponse().getContentAsString();
    }

    // ===== 改密成功后旧 token 立即失效，新密码可重新登录 =====
    @Test
    @DisplayName("J1：改密成功 ⇒ 改前那条 token 立刻失效，且新密码能重新登录（阳性对照）")
    void passwordChangeRevokesThePreChangeToken() throws Exception {
        String token = login(USER_A);
        assertThat(infoCodeOf(token)).as("前置：改密前这条 token 必须是活的").isEqualTo(200);

        MvcResult r = update(token, "{\"oldPassword\":\"" + OLD_PASSWORD + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}");
        assertThat(codeOf(r)).as("改密本体要成功，响应=%s", r.getResponse().getContentAsString()).isEqualTo("200");

        assertThat(infoCodeOf(token)).as("🔴 改了密码旧 token 还能用 = 改了等于没改").isEqualTo(401);
        assertThat(BCrypt.checkpw(NEW_PASSWORD, storedHash(MEMBER_A))).as("库里存的必须是新密码的散列").isTrue();
        assertThat(infoCodeOf(login(USER_A, NEW_PASSWORD))).as("阳性对照：新口令能登录并读到信息").isEqualTo(200);
    }

    // ===== 请求体里塞别人的 telephone/memberId 必须被忽略 =====
    @Test
    @DisplayName("J2：请求体里塞别人的 telephone/memberId ⇒ 被忽略（不是报错、更不是照改）")
    void selfReportedTelephoneIsIgnoredRatherThanHonoured() throws Exception {
        String tokenA = login(USER_A);
        String bHashBefore = storedHash(MEMBER_B);

        MvcResult r = update(tokenA, "{\"oldPassword\":\"" + OLD_PASSWORD + "\",\"newPassword\":\"" + NEW_PASSWORD
                + "\",\"telephone\":\"" + PHONE_B + "\",\"memberId\":" + MEMBER_B + "}");
        assertThat(codeOf(r)).as("响应=%s", r.getResponse().getContentAsString()).isEqualTo("200");

        assertThat(storedHash(MEMBER_B)).as("🔴 B 的密码被改 = 身份还在从入参取").isEqualTo(bHashBefore);
        assertThat(BCrypt.checkpw(NEW_PASSWORD, storedHash(MEMBER_A))).as("被改的必须是会话里那位").isTrue();
    }

    // ===== keepCurrentSession=true 时只踢其它设备 =====
    @Test
    @DisplayName("J6：keepCurrentSession=true ⇒ 当前会话保留、同账号另一条会话被踢")
    void keepCurrentSessionRevokesOnlyOtherDevices() throws Exception {
        String current = login(USER_A);
        // 第二条会话不经 HTTP：sa-token 同账号同设备再登录会返回同一个 token，拿不出两条
        String other = StpMemberUtil.createLoginSession(MEMBER_A);
        assertThat(other).as("夹具：第二条 token 必须与第一条不同").isNotEqualTo(current);
        assertThat(infoCodeOf(other)).as("前置：第二条也得是活的").isEqualTo(200);

        update(current, "{\"oldPassword\":\"" + OLD_PASSWORD + "\",\"newPassword\":\"" + NEW_PASSWORD
                + "\",\"keepCurrentSession\":true}");

        assertThat(infoCodeOf(current)).as("「保留当前设备」这条支路必须真保留").isEqualTo(200);
        assertThat(infoCodeOf(other)).as("其它设备必须被踢").isEqualTo(401);
    }

    @Test
    @DisplayName("J6 默认档：不传 keepCurrentSession ⇒ 同账号全部会话一起失效")
    void defaultRevokesEverySession() throws Exception {
        String first = login(USER_A);
        String second = StpMemberUtil.createLoginSession(MEMBER_A);

        update(first, "{\"oldPassword\":\"" + OLD_PASSWORD + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}");

        assertThat(infoCodeOf(first)).isEqualTo(401);
        assertThat(infoCodeOf(second)).isEqualTo(401);
    }

    // ===== 反例：旧密码错误时不得改动任何数据、也不得踢会话 =====
    @Test
    @DisplayName("旧密码不正确 ⇒ 拒绝、散列没动、会话仍活（失败就踢人 = 送撞库者一个 DoS 开关）")
    void wrongOldPasswordChangesNothingAndKeepsSession() throws Exception {
        String token = login(USER_A);
        String hashBefore = storedHash(MEMBER_A);

        MvcResult r = update(token, "{\"oldPassword\":\"definitely-not-the-old-password\",\"newPassword\":\"" + NEW_PASSWORD + "\"}");
        assertThat(codeOf(r)).isEqualTo("500");
        assertThat(r.getResponse().getContentAsString()).contains("旧密码不正确");

        assertThat(storedHash(MEMBER_A)).as("改密失败却写了库 = 顺序写反").isEqualTo(hashBefore);
        assertThat(infoCodeOf(token)).isEqualTo(200);
    }

    // ===== 口令强度下限 =====
    @Test
    @DisplayName("强度下限：<8 位 / 纯数字 / 含用户名 三类各自被拒，库里散列与会话都不受影响")
    void weakNewPasswordsAreRejected() throws Exception {
        String token = login(USER_A);
        String hashBefore = storedHash(MEMBER_A);

        for (String weak : new String[]{"short1", "1234567890123", USER_A + "-is-inside"}) {
            MvcResult r = update(token, "{\"oldPassword\":\"" + OLD_PASSWORD + "\",\"newPassword\":\"" + weak + "\"}");
            assertThat(codeOf(r)).as("弱口令 %s 必须被拒", weak).isEqualTo("500");
        }
        assertThat(storedHash(MEMBER_A)).isEqualTo(hashBefore);
        assertThat(infoCodeOf(token)).as("三次全被拒 ⇒ 不该顺手踢掉会话").isEqualTo(200);
    }

    // ===== /sso/info 不回显密码散列 =====
    @Test
    @DisplayName("N-8：/sso/info 响应里既没有那段散列、也没有 password 键（改前是整份实体回显）")
    void memberInfoDoesNotEchoThePasswordHash() throws Exception {
        String token = login(USER_A);
        String hash = storedHash(MEMBER_A);

        MvcResult r = mockMvc.perform(get("/sso/info").header("Authorization", "Bearer " + token)).andReturn();
        String body = r.getResponse().getContentAsString();

        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(hash).as("夹具散列形状").startsWith("$2a$");
        assertThat(body).as("阳性对照：本人信息确实回来了").contains(USER_A).contains("\"code\":200");
        assertThat(body).as("🔴 散列回显进浏览器就是泄露").doesNotContain(hash).doesNotContain("$2a$");
        assertThat(body).as("portal 的 ObjectMapper 是 NON_NULL ⇒ 这个键应当整条消失").doesNotContain("\"password\"");
    }

    // ===== 登录失败响应不可区分，防用户名枚举 =====
    @Test
    @DisplayName("N-9：账号不存在 与 密码不正确 的响应体逐字节相同（改前是两条可枚举的文案）")
    void loginFailureResponsesAreIndistinguishable() throws Exception {
        String noSuchUser = mockMvc.perform(post("/sso/login")
                        .param("username", "it_pwd_no_such_user_zz").param("password", "whatever-not-empty"))
                .andReturn().getResponse().getContentAsString();
        String wrongPassword = mockMvc.perform(post("/sso/login")
                        .param("username", USER_A).param("password", "wrong-on-purpose"))
                .andReturn().getResponse().getContentAsString();

        assertThat(noSuchUser).contains("用户名或密码错误").doesNotContain("找不到该用户").doesNotContain("密码不正确");
        assertThat(wrongPassword).as("🔴 两条文案只要差一个字，这条口就是用户名枚举器").isEqualTo(noSuchUser);
    }

    // ===== 旧改密入口必须已从路由下线 =====
    @Test
    @DisplayName("D-1：旧口 /sso/updatePassword 已从路由上消失（404/405），而隔壁新口可达")
    void legacySelfReportedEndpointIsGone() throws Exception {
        int postStatus = mockMvc.perform(post("/sso/updatePassword")
                        .param("telephone", PHONE_B).param("password", "zz").param("authCode", "123456"))
                .andReturn().getResponse().getStatus();
        assertThat(postStatus).as("旧口还在 = 两条改密路并存、守卫只在其中一条").isIn(404, 405);

        // 正向对照：404 不是整片路由坏了——同一个 Controller 上的新入口必须进得到方法体
        String token = login(USER_A);
        assertThat(codeOf(update(token, "{\"oldPassword\":\"x\",\"newPassword\":\"y\"}")))
                .as("新口必须可达（这里要的是参数校验/旧密码校验的码，不是 404）").isEqualTo("500");
    }
}
