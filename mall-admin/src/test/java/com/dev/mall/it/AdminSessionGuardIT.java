package com.dev.mall.it;

import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.common.constant.AuthConstant;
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
 * 批A（2026-10-02 审查修复）· admin 侧两处 NPE 的回归网（T-22 同族 admin 半边）：
 *
 * <p>① 会话缺 {@code adminInfo}（票仍有效）时 {@code /admin/info} 与 {@code /admin/logout} 不得抛裸 NPE
 * （改前 HTTP 500）—— 改后抛 {@code NotLoginException}，由 {@code AdminSaTokenExceptionHandler} 转
 * HTTP 200 + code:401（与批105 会员侧同一修法、同一触发配方）。
 *
 * <p>② {@code /admin/update/{不存在id}} 不得 NPE（改前 {@code rawAdmin.getPassword()} 裸 500）——
 * 改后业务失败码 + 可读文案。
 *
 * <p>触发形状照批97/批105：真登录拿票 ⇒ 把会话里的 adminInfo 摘掉（会话仍在、票仍有效）⇒ 同一张票再打。
 * 夹具管理员占 {@code 998_999_101} 段（本仓 IT 保留段，不与种子 ums_admin 冲突）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-bA-admin-guard-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
class AdminSessionGuardIT {

    private static final long ADMIN_ID = 998_999_101L;
    private static final String USERNAME = "it_bA_admin_guard";
    private static final String PASSWORD = "it-bA-" + Long.toHexString(System.nanoTime());
    private static final String TEST_ONLY_JWT_SECRET = "it-bA-" + UUID.randomUUID();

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
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void fixtures() throws Exception {
        sql("DELETE FROM ums_admin_login_log WHERE admin_id = " + ADMIN_ID,
                "DELETE FROM ums_admin WHERE id = " + ADMIN_ID,
                "INSERT INTO ums_admin (id, username, password, nick_name, note, create_time, status)"
                        + " VALUES (" + ADMIN_ID + ", '" + USERNAME + "', '"
                        + BCrypt.hashpw(PASSWORD, BCrypt.gensalt()) + "', 'it-bA', 'it-bA', NOW(), 1)");
    }

    @AfterEach
    void cleanup() throws Exception {
        sql("DELETE FROM ums_admin_login_log WHERE admin_id = " + ADMIN_ID,
                "DELETE FROM ums_admin WHERE id = " + ADMIN_ID);
    }

    /** 真登录拿票（POST /admin/login 是白名单端点，不经过 AdminAuthWebConfig 的登录拦截） */
    private String login() throws Exception {
        String body = mockMvc.perform(post("/admin/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + USERNAME + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return m.group(1);
    }

    private MvcResult info(String token) throws Exception {
        return mockMvc.perform(get("/admin/info").header("Authorization", "Bearer " + token)).andReturn();
    }

    private static String codeOf(MvcResult r) throws Exception {
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(r.getResponse().getContentAsString());
        return m.find() ? m.group(1) : "NO-CODE:" + r.getResponse().getContentAsString();
    }

    private static void sql(String... statements) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            for (String statement : statements) {
                s.execute(statement);
            }
        }
    }

    private static String queryScalar(String sqlText) throws Exception {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sqlText)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    @Test
    @DisplayName("批A-judge1：会话缺 adminInfo（票有效）⇒ /admin/info 回 200+code:401，不是 HTTP 500")
    void sessionMissingAdminInfoGives401Not500() throws Exception {
        String token = login();
        // 前置阳性：会话完好时照旧 200（证明请求与链路真发对了）
        assertThat(codeOf(info(token))).as("登录后 /admin/info 应先 200").isEqualTo("200");

        // 造前置：把会话里的 adminInfo 摘掉（会话仍在、票仍有效）—— 批97/批105 会员侧的同一配方
        SaSession session = StpUtil.getSessionByLoginId(ADMIN_ID);
        assertThat(session).as("登录后该管理员的会话应在").isNotNull();
        session.delete(AuthConstant.STP_ADMIN_INFO);

        // 同一张票再打 ⇒ 改前这里 NPE → HTTP 500；改后 200 + code:401
        MvcResult r = info(token);
        assertThat(r.getResponse().getStatus()).as("改前这里是 HTTP 500").isEqualTo(200);
        assertThat(codeOf(r)).as("改后应归到未登录口径").isEqualTo("401");
    }

    @Test
    @DisplayName("批A-judge2：同一破会话下 /admin/logout 也回 200+code:401（不许 NPE 裸 500）")
    void logoutWithMissingAdminInfoGives401Not500() throws Exception {
        String token = login();
        StpUtil.getSessionByLoginId(ADMIN_ID).delete(AuthConstant.STP_ADMIN_INFO);

        MvcResult r = mockMvc.perform(post("/admin/logout").header("Authorization", "Bearer " + token)).andReturn();
        assertThat(r.getResponse().getStatus()).as("改前这里是 HTTP 500").isEqualTo(200);
        assertThat(codeOf(r)).as("改后应归到未登录口径").isEqualTo("401");
    }

    @Test
    @DisplayName("批A-judge3：/admin/update/{不存在id} ⇒ 200+code:500+「用户不存在」；阳性对照：改真行仍成功")
    void updateUnknownAdminIsRejectedGracefully() throws Exception {
        String token = login();

        MvcResult missing = mockMvc.perform(post("/admin/update/999999999")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"nickName\":\"x\"}"))
                .andReturn();
        assertThat(missing.getResponse().getStatus())
                .as("改前 rawAdmin.getPassword() NPE 裸 500").isEqualTo(200);
        assertThat(codeOf(missing)).isEqualTo("500");
        assertThat(missing.getResponse().getContentAsString()).contains("用户不存在");

        // 阳性对照：守卫不能把正常路径挡死 —— 改本类夹具那一行照旧成功
        MvcResult ok = mockMvc.perform(post("/admin/update/" + ADMIN_ID)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"nickName\":\"it-updated\"}"))
                .andReturn();
        assertThat(codeOf(ok)).as("阳性对照红了 = 守卫过宽，响应=%s", ok.getResponse().getContentAsString())
                .isEqualTo("200");
        assertThat(queryScalar("SELECT nick_name FROM ums_admin WHERE id = " + ADMIN_ID)).isEqualTo("it-updated");
    }

    /**
     * 批339 · <b>停用即吊销</b>：{@code /admin/updateStatus?status=0} 走的是同一个
     * {@code UmsAdminServiceImpl#update}，改前只 {@code adminCacheService.delAdmin(id)} 清业务缓存，
     * 而 {@code status} 只在 {@code login()} 读一次、拦截器只做 {@code StpUtil.checkLogin()} ⇒
     * <b>被停用的账号拿着旧票还能用满 7 天</b>（{@code application.yml:125-127}：
     * {@code timeout: 604800} + {@code active-timeout: -1}）。这一格只能在真容器里证（单测档没有 Sa-Token 上下文），
     * 所以那侧只钉「谁被触发」与「失败必须响亮」，见 {@code AdminCredentialAndSessionTest}。
     */
    @Test
    @DisplayName("批339-judge5：停用 ⇒ 同一张旧票当场变 401（阳性对照：停用前它打得动业务口）")
    void disablingRevokesTheLiveToken() throws Exception {
        String token = login();
        assertThat(codeOf(info(token))).as("停用前这张票必须能用（否则下面的 401 是空匹配）").isEqualTo("200");

        String body = mockMvc.perform(post("/admin/updateStatus/" + ADMIN_ID + "?status=0")
                        .header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).as("停用本身要回成功，响应=%s", body).contains("\"code\":200");

        assertThat(codeOf(info(token)))
                .as("🔴 停用之后同一张票必须变成未登录（改前它还能用 7 天）")
                .isEqualTo("401");
        assertThat(queryScalar("SELECT status FROM ums_admin WHERE id = " + ADMIN_ID))
                .as("账面确实改成停用了（吊销不是靠把状态改回去演的）").isEqualTo("0");
    }

    /**
     * 批339 留的欠格（归批343）：{@code delete()} 那支的端到端。批339 当时写的卡点是
     * "没有第二枚在职管理员票可用" —— 其实**自删**就是最省的第二条路：被删的那张票即操作票，
     * 删除请求自身在拦截器那一步已经放行，响应照常返回；之后同一张票必须立刻变 401。
     */
    @Test
    @DisplayName("批343（批339 欠格）：删号 ⇒ 同一张旧票当场 401（自删形状：受害者票即操作票）")
    void deletingRevokesTheLiveToken() throws Exception {
        String token = login();
        assertThat(codeOf(info(token))).as("删号前这张票必须能用（否则下面的 401 是空匹配）").isEqualTo("200");

        String body = mockMvc.perform(post("/admin/delete/" + ADMIN_ID)
                        .header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).as("删除本身要回成功，响应=%s", body).contains("\"code\":200");

        assertThat(queryScalar("SELECT COUNT(*) FROM ums_admin WHERE id = " + ADMIN_ID))
                .as("账面确实删掉了").isEqualTo("0");
        assertThat(codeOf(info(token)))
                .as("🔴 删号之后同一张票必须变成未登录（改前它能用满 7 天）")
                .isEqualTo("401");
    }
}