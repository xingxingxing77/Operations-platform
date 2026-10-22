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
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 会员资料编辑接口（{@code POST /sso/profile/update}）的集成测试。
 *
 * <p>保护的行为：客户端能修改的只有白名单内的资料列（昵称、城市、个性签名、头像、生日、性别等），
 * 手机号、积分、状态、会员等级、主键等身份与权益列在请求体里没有入口，传了也会被丢弃，
 * 防止该接口被用于自助提权或篡改他人资料。
 *
 * <p>夹具约束沿用 {@link MemberPasswordGuardIT}：登录态通过真实 HTTP 调用 {@code /sso/login} 建立；
 * 测试会员使用 997_5xx 号段的 id，并在 {@code @AfterEach} 中删净；断言读库走裸 JDBC，
 * 不经过被测代码的 MyBatis 映射。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b52-placeholder-not-a-secret",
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
class MemberProfileUpdateIT {

    private static final long MEMBER_A = 997_511L;
    private static final long MEMBER_B = 997_512L;
    private static final String USER_A = "it_prof_a";
    private static final String USER_B = "it_prof_b";
    private static final String PHONE_A = "19900099751";
    private static final String PHONE_B = "19900099752";
    private static final String PASSWORD = "it-prof-" + Long.toHexString(System.nanoTime());
    private static final String TEST_ONLY_JWT_SECRET = "it-b52-" + UUID.randomUUID();
    /** 会员 A 名下对象 key 的形状（{@code MemberMediaKeys.KEY}）：路径中的归属段必须是 A 自己的 id */
    private static final String ICON_OK = "member/997511/20260928/" + "0123456789abcdef0123456789abcdef" + ".png";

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
        MallMysqlContainer.update(memberSql(MEMBER_A, USER_A, PHONE_A), memberSql(MEMBER_B, USER_B, PHONE_B));
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update("DELETE FROM ums_member WHERE id IN (" + MEMBER_A + "," + MEMBER_B + ")");
    }

    private static String memberSql(long id, String username, String phone) {
        return "INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time, integration, growth, source_type)"
                + " VALUES (" + id + ", '" + username + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                + "', '" + username + "', '" + phone + "', 1, NOW(), 100, 200, 1)";
    }

    /** 用裸 JDBC 读取指定列并拼成一行字符串，便于断言未被改动的列逐字不变 */
    private static String rowOf(long memberId, String columns) throws Exception {
        try (Connection c = MallMysqlContainer.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT " + columns + " FROM ums_member WHERE id=" + memberId)) {
            assertThat(rs.next()).as("夹具会员 %s 不在了", memberId).isTrue();
            StringBuilder sb = new StringBuilder();
            for (String col : columns.split(",")) {
                sb.append(col.trim()).append('=').append(rs.getString(col.trim())).append(' ');
            }
            return sb.toString().trim();
        }
    }

    private String login() throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", USER_A).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return m.group(1);
    }

    private MvcResult update(String token, String json) throws Exception {
        return mockMvc.perform(post("/sso/profile/update")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json)).andReturn();
    }

    private static String bodyOf(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString();
    }

    private static String codeOf(MvcResult r) throws Exception {
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(bodyOf(r));
        return m.find() ? m.group(1) : "NO-CODE:" + bodyOf(r);
    }

    // 正常路径：可改字段落库且回读一致
    @Test
    @DisplayName("J1：昵称/城市/签名能改，且回读与库里一致（本体先跑通）")
    void editableFieldsPersist() throws Exception {
        String token = login();
        MvcResult r = update(token, "{\"nickname\":\"小爱\",\"city\":\"重庆\",\"personalizedSignature\":\"只改这三项\"}");
        assertThat(codeOf(r)).as("响应=%s", bodyOf(r)).isEqualTo("200");
        assertThat(bodyOf(r)).as("响应体要带回新的昵称，前端才能立刻刷新").contains("小爱");
        assertThat(rowOf(MEMBER_A, "nickname, city, personalized_signature"))
                .contains("nickname=小爱").contains("city=重庆").contains("personalized_signature=只改这三项");
    }

    // 身份与权益列即使塞进请求体也必须被丢弃，否则这条接口就成了自助提权入口
    @Test
    @DisplayName("🔴 J2：请求体里塞 phone/integration/status/memberLevelId/id ⇒ 全被丢掉，不是照改")
    void identityColumnsHaveNoEntrance() throws Exception {
        String token = login();
        String before = rowOf(MEMBER_A, "phone, integration, status, member_level_id, source_type");
        String bBefore = rowOf(MEMBER_B, "phone, nickname, integration, status");

        MvcResult r = update(token, "{\"nickname\":\"改掉\",\"phone\":\"13900000000\",\"integration\":999999,"
                + "\"status\":0,\"memberLevelId\":3,\"growth\":99999,\"sourceType\":2,\"id\":" + MEMBER_B + ",\"memberId\":" + MEMBER_B + "}");
        assertThat(codeOf(r)).as("响应=%s", bodyOf(r)).isEqualTo("200");

        assertThat(rowOf(MEMBER_A, "phone, integration, status, member_level_id, source_type"))
                .as("🔴 身份与权益列被动了一列 = 这条口变成自助提权").isEqualTo(before);
        assertThat(rowOf(MEMBER_A, "nickname")).contains("nickname=改掉");
        assertThat(rowOf(MEMBER_B, "phone, nickname, integration, status"))
                .as("🔴 塞 id/memberId 能改到 B = 身份还在从入参取").isEqualTo(bBefore);
    }

    // 未登录一律 401：身份只从登录会话取，不从请求体取
    @Test
    @DisplayName("J3：没登录 ⇒ 401（这条口不在网关免登录名单里，靠会话取身份）")
    void anonymousIsRejected() throws Exception {
        MvcResult r = mockMvc.perform(post("/sso/profile/update")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"nickname\":\"匿名用户\"}")).andReturn();
        assertThat(codeOf(r)).as("响应=%s", bodyOf(r)).isEqualTo("401");
        assertThat(rowOf(MEMBER_A, "nickname")).contains("nickname=" + USER_A);
    }

    // 头像只接受本账号名下的对象 key：外链、他人 key、越界路径一律拒，并用合法 key 做对照
    @Test
    @DisplayName("🔴 J4：icon 外链被拒（成对跑：本账号的 key 必须能过）")
    void iconMustBeAnOwnedKey() throws Exception {
        String token = login();

        for (String bad : new String[]{"http://evil.example.com/a.png", "https://mall-admin-web/a.png",
                "member/997512/20260928/0123456789abcdef0123456789abcdef.png", "member/997511/20260928/../x.png",
                "http://127.0.0.1:9000/mall/x.png?sig=1"}) {
            MvcResult r = update(token, "{\"icon\":\"" + bad + "\"}");
            assertThat(codeOf(r)).as("被拒的是 %s，响应=%s", bad, bodyOf(r)).isNotEqualTo("200");
            assertThat(bodyOf(r)).as("文案要点名规则").contains("头像地址不合法");
        }
        assertThat(rowOf(MEMBER_A, "icon")).as("五发全被拒 ⇒ icon 必须还是原值（夹具里没给）").contains("icon=null");

        MvcResult ok = update(token, "{\"icon\":\"" + ICON_OK + "\"}");
        assertThat(codeOf(ok)).as("阳性对照：本账号的合法 key 要能过，响应=%s", bodyOf(ok)).isEqualTo("200");
        assertThat(rowOf(MEMBER_A, "icon")).contains("icon=" + ICON_OK);
    }

    // 超长值必须在服务端被拒且不落库：数据库是严格模式，放下去只会抛用户看不懂的错误
    @Test
    @DisplayName("J5：超长在服务端就被拒（sql_mode 是 STRICT，交下去只会抛用户看不懂的错误）")
    void overLengthIsRejectedNotTruncated() throws Exception {
        String token = login();
        String before = rowOf(MEMBER_A, "nickname, personalized_signature");

        MvcResult r = update(token, "{\"nickname\":\"" + "长".repeat(65) + "\"}");
        assertThat(codeOf(r)).isNotEqualTo("200");
        assertThat(bodyOf(r)).as("文案要给出上限与实际长度").contains("昵称最长 64 字符");

        MvcResult r2 = update(token, "{\"personalizedSignature\":\"" + "签".repeat(201) + "\"}");
        assertThat(codeOf(r2)).isNotEqualTo("200");
        assertThat(bodyOf(r2)).contains("个性签名最长 200 字符");

        assertThat(rowOf(MEMBER_A, "nickname, personalized_signature"))
                .as("被拒的两次都不许留下截断后的值").isEqualTo(before);
    }

    // 生日严格按 yyyy-MM-dd 校验且不许晚于今天，合法值正常落库
    @Test
    @DisplayName("J6：生日严格 yyyy-MM-dd、不许晚于今天；合法值落成 date")
    void birthdayIsValidatedStrictly() throws Exception {
        String token = login();

        for (String bad : new String[]{"2030-01-01", "2000-13-45", "2000-1-1", "20000101", ""}) {
            MvcResult r = update(token, "{\"birthday\":\"" + bad + "\"}");
            assertThat(codeOf(r)).as("被拒的是 [%s]，响应=%s", bad, bodyOf(r)).isNotEqualTo("200");
        }
        assertThat(rowOf(MEMBER_A, "birthday")).as("五发全被拒 ⇒ birthday 必须还是原值（夹具里没给）").contains("birthday=null");

        MvcResult ok = update(token, "{\"birthday\":\"1998-06-07\"}");
        assertThat(codeOf(ok)).as("阳性对照，响应=%s", bodyOf(ok)).isEqualTo("200");
        assertThat(rowOf(MEMBER_A, "birthday")).contains("birthday=1998-06-07");
    }

    // 空请求体明确拒绝，不做"什么都没改也算成功"；性别只认 0/1/2
    @Test
    @DisplayName("J7：一个字段都没传 ⇒ 明确拒，不做「什么都没改也算成功」；性别只认 0/1/2")
    void emptyPayloadAndGenderRange() throws Exception {
        String token = login();

        assertThat(codeOf(update(token, "{}"))).isNotEqualTo("200");
        assertThat(bodyOf(update(token, "{}"))).contains("没有要修改的资料项");
        assertThat(codeOf(update(token, "{\"gender\":7}"))).isNotEqualTo("200");
        assertThat(bodyOf(update(token, "{\"gender\":7}"))).contains("性别只能是 0（未知）、1（男）、2（女）");

        MvcResult ok = update(token, "{\"gender\":2}");
        assertThat(codeOf(ok)).as("阳性对照：合法值要过，响应=%s", bodyOf(ok)).isEqualTo("200");
        assertThat(rowOf(MEMBER_A, "gender")).contains("gender=2");
    }
}
