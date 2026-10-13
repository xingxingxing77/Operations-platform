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
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.MockMvc;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * AI 短期票换发与校验（批66-2，契约 {@code plan/04} §6 冻结表第一行 + B-F1）。
 *
 * <p>四发判据的落点：
 * <ul>
 *   <li>J1 = 卡上判据①「未登录 ⇒ 401」。<b>真实 HTTP status 一并记进断言消息</b>：本仓会员端未登录的形状是
 *       T-40 定下的「HTTP 200 + body code:401」（{@code PortalSaTokenExceptionHandler}），
 *       而「真 HTTP 401」是 mall-ai 那条新通道的口径（B-F2），两者不同批、不要混。</li>
 *   <li>J2 = 判据③「{@code expiresIn} 与权威 {@code sessionId} 回显逐字符合契约」，附带证「前端请求里没有
 *       memberId 这个位置」——这一格是形状断言：端点压根不收 body。</li>
 *   <li>J3 = 判据②「换到的票真能用」的<b>可在 IT 档里点着的那一半</b>（回调校验认这张票，且认出来的是本人）；
 *       「打通 mall-ai 的流」那一半要真服务，走本批 E2E 读数。配三条对照：新票可用 / 没发过的票不可用 /
 *       B 的票只解出 B。</li>
 *   <li>J4 = 票过期那一格（B-F1 的 {@code expiresIn} 到点要真失效，不是只回显一个数）。</li>
 * </ul>
 *
 * <p>纪律沿用 {@link MemberProfileUpdateIT}：会员态由真 {@code /sso/login} 建立；夹具走 997_6xx 段并在
 * {@code @AfterEach} 删净；改 ttl 用 {@link ReflectionTestUtils} 打临时补丁并<b>当轮复原</b>
 * （不为测试在生产类上开 setter）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b66-placeholder-not-a-secret",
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
class AiTicketIT {

    private static final long MEMBER_A = 997_611L;
    private static final long MEMBER_B = 997_612L;
    private static final String USER_A = "it_ticket_a";
    private static final String USER_B = "it_ticket_b";
    private static final String PASSWORD = "it-ticket-" + Long.toHexString(System.nanoTime());
    private static final String INTERNAL_TOKEN = "it-b66-placeholder-not-a-secret";
    private static final Pattern UUID_RE =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private com.dev.mall.portal.ai.AiTicketService aiTicketService;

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
        registry.add("SA_TOKEN_JWT_SECRET", () -> "it-b66-" + java.util.UUID.randomUUID());
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
        MallMysqlContainer.update(memberSql(MEMBER_A, USER_A), memberSql(MEMBER_B, USER_B));
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update("DELETE FROM ums_member WHERE id IN (" + MEMBER_A + "," + MEMBER_B + ")");
    }

    private static String memberSql(long id, String username) {
        return "INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time, integration, growth, source_type)"
                + " VALUES (" + id + ", '" + username + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                + "', '" + username + "', '1990009976" + (id % 10) + "', 1, NOW(), 100, 200, 1)";
    }

    private String login(String username) throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", username).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return m.group(1);
    }

    private MvcResult exchange(String token) throws Exception {
        return mockMvc.perform(post("/member/ai/ticket")
                .header("Authorization", "Bearer " + token)).andReturn();
    }

    private JsonNode dataOf(MvcResult r) throws Exception {
        return json.readTree(r.getResponse().getContentAsString()).path("data");
    }

    private static String codeOf(MvcResult r) throws Exception {
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(r.getResponse().getContentAsString());
        return m.find() ? m.group(1) : "NO-CODE:" + r.getResponse().getContentAsString();
    }

    /** 走内部接口问「这张票有效吗」——mall-ai 用的就是这一条路，所以这条也是它那条路的形状。 */
    private JsonNode verify(String ticket) throws Exception {
        MvcResult r = mockMvc.perform(post("/internal/ai/ticket/verify")
                        .header("X-Mall-Internal-Token", INTERNAL_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ticket\":\"" + ticket + "\"}"))
                .andReturn();
        assertThat(codeOf(r)).as("内部接口响应=%s", r.getResponse().getContentAsString()).isEqualTo("200");
        return dataOf(r);
    }

    // ===== J1 =====
    @Test
    @DisplayName("J1：未登录换票 ⇒ body code:401（本仓会员端 T-40 形状；真 HTTP 401 是 mall-ai 那条新通道）")
    void anonymousCannotExchange() throws Exception {
        MvcResult r = mockMvc.perform(post("/member/ai/ticket")).andReturn();
        assertThat(codeOf(r)).as("响应=%s", r.getResponse().getContentAsString()).isEqualTo("401");
        // 阳性对照：同一发带上登录态就该 200，否则「401」可能只是端点压根没接上
        String token = login(USER_A);
        MvcResult ok = exchange(token);
        assertThat(codeOf(ok)).as("阳性对照响应=%s", ok.getResponse().getContentAsString()).isEqualTo("200");
        assertThat(dataOf(ok).path("ticket").asText()).isNotBlank();
    }

    // ===== J2 =====
    @Test
    @DisplayName("🔴 J2：响应四字段逐字符合契约，且票是内存态（expiresIn=300、sessionId 服务端权威、scope=[chat,search]）")
    void contractFieldsAreExact() throws Exception {
        String token = login(USER_A);
        JsonNode data = dataOf(exchange(token));

        assertThat(data.path("ticket").asText()).as("票必须发出来").isNotBlank();
        assertThat(data.path("expiresIn").asLong()).as("B-F1：契约钉死 300").isEqualTo(300L);
        // 🔴 收口轮修正（2026-09-28）：scope 是 JSON 数组，而 ArrayNode.asText() 恒回空串
        // （ContainerNode.asText() { return ""; }，jackson-databind 2.x 源码）⇒ 原来那句
        // isEqualTo("chat") 在真跑里必红。契约面本来就是数组（AiTicketResult.scope: string[]）。
        // 🔴 2026-09-29 批⑤-5：数组多了一档 search（mall-search 的 GET /aiSearch 转发 mall-ai /retrieval/search 要用），
        // 逐位断言是刻意的 —— 用 contains 就抓不到「两条顺序颠倒」这类契约漂移。
        assertThat(data.path("scope").isArray()).as("scope 契约是数组").isTrue();
        assertThat(data.path("scope").size()).isEqualTo(2);
        assertThat(data.path("scope").get(0).asText()).isEqualTo("chat");
        assertThat(data.path("scope").get(1).asText()).isEqualTo("search");
        String sessionId = data.path("sessionId").asText();
        assertThat(sessionId).as("服务端权威 sessionId 要是个 UUID 形状").matches(UUID_RE);

        // 「memberId 永不出现在前端请求里」的形状证据：不收 body 的口，带一个假 memberId 的 body 也换得到票，
        // 且解出来的人永远是登录那位
        MvcResult withBody = mockMvc.perform(post("/member/ai/ticket")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"memberId\":" + MEMBER_B + "}"))
                .andReturn();
        assertThat(codeOf(withBody)).isEqualTo("200");
        JsonNode v = verify(dataOf(withBody).path("ticket").asText());
        assertThat(v.path("valid").asBoolean()).isTrue();
        assertThat(v.path("memberId").asLong()).as("🔴 入参塞 B 的 id 要解不出 B").isEqualTo(MEMBER_A);
    }

    // ===== J3 =====
    @Test
    @DisplayName("🔴 J3：换到的票真能用（阳性）+ 没发过的票不能用（阴性）+ B 的票只解出 B（越权对照）")
    void ticketResolvesToItsOwnMemberOnly() throws Exception {
        JsonNode a = dataOf(exchange(login(USER_A)));
        String ticketA = a.path("ticket").asText();

        JsonNode va = verify(ticketA);
        assertThat(va.path("valid").asBoolean()).as("新换的票必须可用").isTrue();
        assertThat(va.path("memberId").asLong()).isEqualTo(MEMBER_A);
        assertThat(va.path("sessionId").asText()).as("校验回来的 sessionId 要与换票响应逐字相同")
                .isEqualTo(a.path("sessionId").asText());
        assertThat(va.path("expiresIn").asLong()).as("剩余有效期要落在 300 这一档").isBetween(295L, 300L);

        // 阴性：同一形状、换一个没发过的串。不带这条，「valid=true」可能只是「只要有串就 true」
        JsonNode fake = verify("deadbeefdeadbeefdeadbeefdeadbeef");
        assertThat(fake.path("valid").asBoolean()).as("没发过的票必须不可用").isFalse();
        assertThat(fake.path("expired").asBoolean()).as("没发过的不是「过期」，两位要能分开").isFalse();

        // 越权对照：B 的票解出 B，且 A 那张票的串不能带着 B 的会话跑
        JsonNode b = dataOf(exchange(login(USER_B)));
        JsonNode vb = verify(b.path("ticket").asText());
        assertThat(vb.path("memberId").asLong()).as("B 的票只能解出 B").isEqualTo(MEMBER_B);
        assertThat(vb.path("sessionId").asText()).isNotEqualTo(a.path("sessionId").asText());
    }

    // ===== J4 =====
    @Test
    @DisplayName("J4：ttl 到点真失效（expired 单独一位，前端据此只重换票不登出）")
    void expiredTicketIsMarkedExpired() throws Exception {
        Object original = ReflectionTestUtils.getField(aiTicketService, "ttlSeconds");
        try {
            ReflectionTestUtils.setField(aiTicketService, "ttlSeconds", 0L);
            String ticket = dataOf(exchange(login(USER_A))).path("ticket").asText();

            JsonNode v = verify(ticket);
            assertThat(v.path("valid").asBoolean()).as("ttl=0 换到的票当场就该过期").isFalse();
            assertThat(v.path("expired").asBoolean()).as("过期要报 expired，不是报「没这张票」").isTrue();
        } finally {
            ReflectionTestUtils.setField(aiTicketService, "ttlSeconds", original);
        }
        // 复原证明：换一张新票又要能用，否则这条 finally 就是个装饰
        JsonNode after = verify(dataOf(exchange(login(USER_A))).path("ticket").asText());
        assertThat(after.path("valid").asBoolean()).as("ttl 复原后必须立刻恢复可用").isTrue();
    }

    // ===== J6（批344） =====
    @Test
    @DisplayName("🔴 批344-J6：同一登录态连续换票 ⇒ sessionId 逐字恒等（换票不再打散 mall-ai 的 thread）；票面仍每张都新")
    void renewalKeepsTheLoginScopedSession() throws Exception {
        String token = login(USER_A);
        JsonNode first = dataOf(exchange(token));
        JsonNode second = dataOf(exchange(token));

        assertThat(second.path("sessionId").asText())
                .as("🔴 批344 核心（改前每次 UUID.randomUUID ⇒ 本格必红）：换票不得再换 sessionId")
                .isEqualTo(first.path("sessionId").asText());
        assertThat(second.path("ticket").asText()).as("票本身仍每张都新发").isNotEqualTo(first.path("ticket").asText());
        assertThat(verify(second.path("ticket").asText()).path("sessionId").asText())
                .as("新票在校验侧也要解出同一会话").isEqualTo(first.path("sessionId").asText());
    }

    // ===== J7（批344） =====
    @Test
    @DisplayName("🔴 批344-J7：重登 ⇒ sessionId 换新（is-share:false 每次登录新 token —— 登录会话语义的负半）")
    void reloginStartsANewAiSession() throws Exception {
        String firstToken = login(USER_A);
        String before = dataOf(exchange(firstToken)).path("sessionId").asText();

        mockMvc.perform(post("/sso/logout").header("Authorization", "Bearer " + firstToken)).andReturn();
        String secondToken = login(USER_A);
        assertThat(secondToken).as("is-share:false ⇒ 重登必须发新 token（本条判据的前置）").isNotEqualTo(firstToken);

        String after = dataOf(exchange(secondToken)).path("sessionId").asText();
        assertThat(after).as("新登录会话 ⇒ 新 AI 会话（否则等于把会话绑到了账号而不是登录态）").isNotEqualTo(before);
    }

    // ===== J5 =====
    @Test
    @DisplayName("🔴 J5：内部校验口没有 X-Mall-Internal-Token 就进不去（D41 的守卫覆盖到 /internal/ai/**）")
    void internalVerifyNeedsCredential() throws Exception {
        String ticket = dataOf(exchange(login(USER_A))).path("ticket").asText();

        MvcResult noHeader = mockMvc.perform(post("/internal/ai/ticket/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ticket\":\"" + ticket + "\"}")).andReturn();
        assertThat(codeOf(noHeader)).as("缺凭据要真被拒，响应=%s", noHeader.getResponse().getContentAsString())
                .isNotEqualTo("200");

        MvcResult wrongHeader = mockMvc.perform(post("/internal/ai/ticket/verify")
                .header("X-Mall-Internal-Token", "not-the-real-one")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ticket\":\"" + ticket + "\"}")).andReturn();
        assertThat(codeOf(wrongHeader)).as("凭据不对也要真被拒").isNotEqualTo("200");

        // 阳性对照：同一张票带上正确凭据要能过，否则上面两发是恒真
        assertThat(verify(ticket).path("valid").asBoolean()).isTrue();
    }
}
