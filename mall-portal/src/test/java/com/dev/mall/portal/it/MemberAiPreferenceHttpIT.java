package com.dev.mall.portal.it;

import cn.hutool.crypto.digest.BCrypt;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批143：`/member/ai/preference` 四条端点的 <b>真 HTTP 端到端</b>。
 *
 * <p>批142 的 {@link MemberAiPreferenceIT} 是"真 MySQL + 真 DAO + 真 Service"那一档 —— 它直调 service，
 * ⛔ 断不到三条只有 HTTP 面才成立的事：
 * <ol>
 *   <li><b>会员口的鉴权形状</b>：匿名进 `/member/ai/preference` 必须是本仓口径 `HTTP 200 + body code:401`
 *       （T-40，{@code PortalSaTokenExceptionHandler}），而不是裸 500 或放行；</li>
 *   <li><b>内部口认的是内部凭据</b>（D41）：缺 / 错 `X-Mall-Internal-Token` 要回<b>真 HTTP 401</b>
 *       （{@code InternalAuthInterceptor}），这条在 service 层根本不存在；</li>
 *   <li><b>"身份只从会话取"是形状事实</b>：会员口请求里没有 memberId 这个位置 —— 带一个别人的 memberId
 *       参数进来，读到的仍是登录者自己（与《换票口》同一条纪律，{@code plan/08} 批74 判据④）。</li>
 * </ol>
 *
 * <p>工装照 {@link AiTicketIT}：会员态由真 {@code /sso/login} 建立；夹具走 997_7xx 段并在 {@code @AfterEach} 删净；
 * 内部口凭据用与 {@code mall.internal.token} 同值的测试占位串（不是任何环境的凭据）。反证类断言一律紧跟阳性对照。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=" + MemberAiPreferenceHttpIT.INTERNAL_TOKEN,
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
class MemberAiPreferenceHttpIT {

    static final String INTERNAL_TOKEN = "it-b143-placeholder-not-a-secret";

    private static final long MEMBER_A = 997_711L;
    private static final long MEMBER_B = 997_712L;
    private static final String USER_A = "it_aiph_a";
    private static final String USER_B = "it_aiph_b";
    private static final String PASSWORD = "it-aiph-" + Long.toHexString(System.nanoTime());

    @Autowired
    private MockMvc mockMvc;

    private final ObjectMapper json = new ObjectMapper();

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
        registry.add("SA_TOKEN_JWT_SECRET", () -> "it-b143-" + UUID.randomUUID());
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
        MallMysqlContainer.update(memberSql(MEMBER_A, USER_A, "19900099771"),
                memberSql(MEMBER_B, USER_B, "19900099772"));
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM ums_member_ai_preference WHERE member_id IN (" + MEMBER_A + "," + MEMBER_B + ")",
                "DELETE FROM ums_member WHERE id IN (" + MEMBER_A + "," + MEMBER_B + ")");
        assertThat(MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM ums_member_ai_preference"
                + " WHERE member_id IN (" + MEMBER_A + "," + MEMBER_B + ")")).as("偏好夹具行未删净").isZero();
    }

    private static String memberSql(long id, String username, String phone) {
        return "INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time)"
                + " VALUES (" + id + ", '" + username + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                + "', '" + username + "', '" + phone + "', 1, NOW())";
    }

    private String login(String username) throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", username).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return m.group(1);
    }

    /** 内部口写（mall-ai 的唯一正确姿势：memberId 由调用方从票里解出后传）。 */
    private JsonNode internalWrite(long memberId, String preferencesJson) throws Exception {
        MvcResult r = mockMvc.perform(post("/internal/ai/preference")
                        .header("X-Mall-Internal-Token", INTERNAL_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"memberId\":" + memberId + ",\"preferences\":" + preferencesJson + "}"))
                .andReturn();
        String body = r.getResponse().getContentAsString();
        assertThat(codeOf(body)).as("内部写响应=%s", body).isEqualTo("200");
        return json.readTree(body).path("data");
    }

    private JsonNode internalRead(long memberId) throws Exception {
        MvcResult r = mockMvc.perform(get("/internal/ai/preference")
                        .param("memberId", String.valueOf(memberId))
                        .header("X-Mall-Internal-Token", INTERNAL_TOKEN))
                .andReturn();
        String body = r.getResponse().getContentAsString();
        assertThat(codeOf(body)).as("内部读响应=%s", body).isEqualTo("200");
        return json.readTree(body).path("data");
    }

    private JsonNode memberRead(String token, String... extraQuery) throws Exception {
        var req = get("/member/ai/preference").header("Authorization", "Bearer " + token);
        for (int i = 0; i + 1 < extraQuery.length; i += 2) {
            req = req.param(extraQuery[i], extraQuery[i + 1]);
        }
        MvcResult r = mockMvc.perform(req).andReturn();
        String body = r.getResponse().getContentAsString();
        assertThat(codeOf(body)).as("会员读响应=%s", body).isEqualTo("200");
        return json.readTree(body).path("data");
    }

    private static String codeOf(String body) {
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(body);
        return m.find() ? m.group(1) : "NO-CODE:" + body;
    }

    private String storedJson(long memberId) {
        return MallMysqlContainer.scalarString(
                "SELECT CAST(preferences AS CHAR) FROM ums_member_ai_preference WHERE member_id = " + memberId);
    }

    // ===== 判据①：两条通道各自的鉴权形状 =====
    @Test
    @DisplayName("判据①：会员口匿名 ⇒ HTTP 200 + body code:401；内部口缺/错凭据 ⇒ 真 HTTP 401")
    void anonymousMemberIsBodyCode401AndInternalNeedsCredential() throws Exception {
        // 会员口：本仓会员端未登录的统一形状是 body 码 401（T-40）
        MvcResult anonMember = mockMvc.perform(get("/member/ai/preference")).andReturn();
        assertThat(anonMember.getResponse().getStatus()).as("会员口匿名仍是 HTTP 200").isEqualTo(200);
        assertThat(codeOf(anonMember.getResponse().getContentAsString())).as("会员口匿名要 body code:401").isEqualTo("401");
        // 阳性对照：同一发带登录态就该 200，否则上面的 401 可能只是端点压根没接上
        assertThat(codeOf(mockMvc.perform(get("/member/ai/preference")
                .header("Authorization", "Bearer " + login(USER_A))).andReturn().getResponse().getContentAsString()))
                .as("阳性对照：带登录态必须 200").isEqualTo("200");

        // 内部口：缺凭据 ⇒ 真 HTTP 401（InternalAuthInterceptor，D41）
        mockMvc.perform(get("/internal/ai/preference").param("memberId", String.valueOf(MEMBER_A)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        // 错凭据 ⇒ 同样被拒（"配了但值不对"不能被放行）
        mockMvc.perform(get("/internal/ai/preference").param("memberId", String.valueOf(MEMBER_A))
                        .header("X-Mall-Internal-Token", "not-the-real-one"))
                .andExpect(status().isUnauthorized());
        // 阳性对照：正确凭据要能过，否则上面两发可能只是端点不可达
        assertThat(internalRead(MEMBER_A)).as("阳性对照：带正确凭据要回得到 data").isNotNull();
    }

    // ===== 判据②：会员口只读到自己，请求里没有 memberId 这个位置 =====
    @Test
    @DisplayName("判据②：会员口读的是自己那一行；塞别人的 memberId 参数也读不到别人")
    void memberReadReturnsOwnRowAndIgnoresAnyMemberIdParam() throws Exception {
        internalWrite(MEMBER_A, "{\"budget\":1000,\"scene\":\"通勤\"}");
        internalWrite(MEMBER_B, "{\"budget\":999}");

        JsonNode mine = memberRead(login(USER_A));
        assertThat(mine.path("budget").asInt()).as("读到的是 A 自己的预算").isEqualTo(1000);
        assertThat(mine.path("budget").asInt()).as("⛔ 不是 B 的").isNotEqualTo(999);

        // 🔴 形状断言：会员口不收 memberId（controller 方法无该参数）⇒ 塞 B 的 id 进去，读到的仍是 A
        JsonNode forced = memberRead(login(USER_A), "memberId", String.valueOf(MEMBER_B));
        assertThat(forced.path("budget").asInt()).as("塞别人的 id 也要读到自己（身份只从会话取）").isEqualTo(1000);
    }

    // ===== 判据③：会员自助清除只清自己 =====
    @Test
    @DisplayName("判据③：A 的自助清除只清 A，B 那一行必须原样（WHERE 写丢就全员连坐）")
    void memberClearOnlyClearsOwnRow() throws Exception {
        internalWrite(MEMBER_A, "{\"scene\":\"出差\"}");
        internalWrite(MEMBER_B, "{\"scene\":\"送礼\"}");

        MvcResult r = mockMvc.perform(post("/member/ai/preference/clear")
                .header("Authorization", "Bearer " + login(USER_A))).andReturn();
        String body = r.getResponse().getContentAsString();
        assertThat(codeOf(body)).as("清除回执=%s", body).isEqualTo("200");
        assertThat(json.readTree(body).path("data").path("cleared").asInt()).as("清除要回真行数").isEqualTo(1);

        assertThat(memberRead(login(USER_A))).as("A 读回空").isEmpty();
        // 阳性对照：B 那条不许被连坐
        assertThat(memberRead(login(USER_B)).path("scene").asText()).as("B 的场景必须原样").isEqualTo("送礼");
    }

    // ===== 判据④：内部口写受白名单约束，且读回一致 =====
    @Test
    @DisplayName("判据④：内部口写只落白名单键（敏感键不进库），读回与落库一致")
    void internalWriteIsWhitelistedAndRoundTrips() throws Exception {
        JsonNode kept = internalWrite(MEMBER_A,
                "{\"budget\":500,\"scene\":\"送礼\",\"phone\":\"13800001234\",\"nickname\":\"张三\"}");

        assertThat(kept.has("budget")).as("预算键落库").isTrue();
        assertThat(kept.has("scene")).as("场景键落库").isTrue();
        assertThat(kept.has("phone")).as("🔴 白名单外键（敏感）不许出现在返回里").isFalse();
        assertThat(kept.has("nickname")).isFalse();

        JsonNode roundTrip = internalRead(MEMBER_A);
        assertThat(roundTrip.path("budget").asInt()).isEqualTo(500);
        assertThat(roundTrip.path("scene").asText()).isEqualTo("送礼");

        String stored = storedJson(MEMBER_A);
        assertThat(stored).as("库里那份含白名单值").contains("500").contains("送礼");
        assertThat(stored).as("🔴 敏感键一次都没进库（D43 红线：白名单外禁入）")
                .doesNotContain("phone").doesNotContain("13800001234").doesNotContain("张三");
    }
}
