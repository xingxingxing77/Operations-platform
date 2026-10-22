package com.dev.mall.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * AI 查询端点 {@code POST /internal/ai/query} 的闸门审计行为：被闸门拒绝的每次请求必须在
 * {@code ums_risk_event} 表里恰好新增一行（{@code event_type='ai_text2sql'}），而被放行的请求
 * 不得写审计行——「恰好 +1」必须来自闸门判定，而不是"凡是打这个 URL 就记一笔"。
 *
 * <p>两条"根本没进闸门"的路径也必须不写审计行，作为对照：
 * 内部令牌错误 → 拦截器 401；请求体非法 JSON → Spring 400。
 *
 * <p>夹具自带只读账号：在测试容器里用 root 建一个只授 SELECT 的账号（{@code it_} 前缀，
 * 容器一次性、跑完即回收），闸门②的只读数据源指向同一个容器；产品环境的只读账号是部署件，不在这里管。
 *
 * <p>本类刻意<b>不</b> import {@code AdminItAuthSeam}：{@code /internal/**} 在
 * {@code AdminAuthWebConfig} 的放行名单里，「只需内部令牌、不需要后台登录态」本身就是被测契约的一部分。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b76-ai-query-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
class AiQueryGateAuditIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b76-" + UUID.randomUUID();
    private static final String TOKEN = "it-b76-ai-query-placeholder-not-a-secret";
    private static final String URL = "/internal/ai/query";

    // 闸门② 的只读账号：本类自己在容器里建一个（CREATE USER + 只授 SELECT）。理由：
    // 产品环境的只读账号是部署件（归部署方/DBA 管），但测试容器是夹具自己的东西——
    // 没有它，「闸门②放行会怎样」（放行那几条用例 / 「放行不写审计行」的对照）永远验证不了。
    // 账号名带 it_ 前缀，且这些容器是一次性的（跑完即回收）。
    private static final String READONLY_USER = "it_ai_ro";
    private static final String READONLY_PASSWORD = "it-ai-ro-" + UUID.randomUUID();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        // 建只读账号必须排在 start() 之后——容器没起时 getMappedPort() 会抛
        // "Mapped port can only be obtained after the container is started"（第一版写成 @BeforeAll 就是这么失败的）。
        provisionReadOnlyAccount();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
        // 闸门②（只读账号）：指向同一个容器，但用本类自建的只读账号——主数据源完全不受影响。
        registry.add("mall.ai.query.readonly-url", AdminItMiddleware::jdbcUrl);
        registry.add("mall.ai.query.readonly-username", () -> READONLY_USER);
        registry.add("mall.ai.query.readonly-password", () -> READONLY_PASSWORD);
    }

    /**
     * 在夹具容器里建只读账号（幂等）——这是夹具的自建件，产品环境的只读账号仍归部署方管理。
     * 授权只给 SELECT，且限定在夹具当前库上（DATABASE()）。
     */
    /**
     * 用 root 建只读账号——夹具里的 app 账号（mall_it）没有 CREATE USER 权限（第一版拿它建，
     * 报 Access denied; you need … the CREATE USER privilege(s)）。root 口令由 Testcontainers 的
     * MySQLContainer 决定，不同版本取值不同，所以按候选口令逐个试；试不通就直接失败，
     * 不退回"用主账号当只读账号"（那等于把闸门②做成不存在）。
     */
    private static void provisionReadOnlyAccount() {
        SQLException last = null;
        for (String rootPw : List.of("test", "mall_it")) {
            try (Connection c = DriverManager.getConnection(AdminItMiddleware.jdbcUrl(), "root", rootPw);
                 Statement s = c.createStatement()) {
                String schema = "mall_admin_it";
                try (ResultSet rs = s.executeQuery("SELECT DATABASE()")) {
                    if (rs.next() && rs.getString(1) != null) {
                        schema = rs.getString(1);
                    }
                }
                s.executeUpdate("CREATE USER IF NOT EXISTS '" + READONLY_USER + "'@'%' IDENTIFIED BY '"
                        + READONLY_PASSWORD + "'");
                s.executeUpdate("GRANT SELECT ON `" + schema + "`.* TO '" + READONLY_USER + "'@'%'");
                s.executeUpdate("FLUSH PRIVILEGES");
                return;
            } catch (SQLException e) {
                last = e;
            }
        }
        throw new IllegalStateException("夹具里建只读账号失败（root 两个候选口令都试过）："
                + (last == null ? "?" : last.getMessage()), last);
    }

    @BeforeEach
    void cleanBefore() throws SQLException {
        deleteAiText2SqlRows();
    }

    @AfterEach
    void cleanAfter() throws SQLException {
        deleteAiText2SqlRows();
    }

    @Test
    void everyRejectedGateWritesExactlyOneRow() throws Exception {
        assertThat(rows()).as("前置：夹具已清干净").isZero();

        // 闸门② 的只读账号由本类在夹具容器里自建，因此它不再"必然拒"。
        // 所以这里只调会拒的三种（①③④）；"闸门②放行"的行为由下面两个用例覆盖
        //（放行且返回数据 / 放行不写审计行）。
        int[] gates = {
                callAndGate("{\"view\":\"pms_member\",\"columns\":[\"id\"],\"limit\":5}"),          // ① 视图不在白名单
                callAndGate("{\"view\":\"v_ai_product_overview\",\"columns\":[\"product_id\"],\"limit\":201}"), // ③ limit 超上界
                callAndGate("{\"view\":\"v_ai_product_overview\",\"columns\":[\"member_phone\"],\"limit\":5}"), // ④ 脱敏黑名单
        };

        assertThat(gates).as("三发各自的 rejectedGate（逐发点名，不是「有个数就行」）")
                .containsExactly(1, 3, 4);
        assertThat(rows()).as("每一发拒绝恰好一行").isEqualTo(3);

        // 审计行的形状：类型/来源/处置，以及 detail 里记的是命中的规则而不是原始输入
        List<String> detail = queryStrings(
                "SELECT CONCAT(event_type,'|',source,'|',action,'|',JSON_UNQUOTE(JSON_EXTRACT(detail,'$.gate'))) "
                        + "FROM ums_risk_event WHERE event_type='ai_text2sql' ORDER BY id");
        assertThat(detail).containsExactly(
                "ai_text2sql|mall-ai|block|1",
                "ai_text2sql|mall-ai|block|3",
                "ai_text2sql|mall-ai|block|4");

        // detail 只装白名单字段——断言用"键恰好是这三个"，而不是黑名单式地数有没有敏感词。
        // 视图名与命中的列名本来就该进 detail（契约是"记命中规则 + 视图名"），而"原始输入"指的是
        // 用户那句话——本接口的请求体里没有。改用键白名单断言后才是可证伪的：
        // 将来谁往 detail 里多塞一个键（比如 rawQuestion），这条会立刻失败。
        List<String> details = queryStrings(
                "SELECT CAST(detail AS CHAR) FROM ums_risk_event WHERE event_type='ai_text2sql' ORDER BY id");
        assertThat(details).hasSize(3).allSatisfy(d -> {
            List<String> names = new ArrayList<>();
            objectMapper.readTree(d).fieldNames().forEachRemaining(names::add);
            assertThat(names).containsExactlyInAnyOrder("gate", "reason", "view");
        });
    }

    /**
     * 验证被放行的请求：白名单视图上的合法查询放行并返回数据，{@code limit=200} 正好在上界也放行
     * （不是截断到 200，也不是拒绝），且放行不写审计行（{@code ums_risk_event} 不增行）。
     */
    @Test
    void whitelistedQueryPassesGateTwoAndReturnsRows() throws Exception {
        assertThat(rows()).as("前置：夹具已清干净").isZero();

        Map<String, Object> ok = callAndRows("{\"view\":\"v_ai_product_overview\",\"columns\":[\"product_id\"],\"limit\":5}");
        assertThat(ok.get("gate")).as("闸门②过了 ⇒ 不该再回 rejectedGate").isEqualTo(-1);
        assertThat((Integer) ok.get("rowCount")).as("真从视图取回行（视图由夹具的 upgrade-t57.sql 建）").isNotNull();
        assertThat(rows()).as("🔴 判据⑤ 的阳性对照：**放行 ⇒ 不增行**").isZero();

        // 另一半边界：limit 正好等于上界 200 时放行（不是截断到 200，也不是拒绝）
        Map<String, Object> atBound = callAndRows("{\"view\":\"v_ai_product_overview\",\"columns\":[\"product_id\"],\"limit\":200}");
        assertThat(atBound.get("gate")).as("limit=200 是**上界**，必须放行").isEqualTo(-1);
        assertThat(rows()).as("放行不发留痕").isZero();

        // 对照（防止"两条都被放行"时放行断言恒真）：limit=201 只比上界多 1，必须拒在闸门③
        assertThat(callAndGate("{\"view\":\"v_ai_product_overview\",\"columns\":[\"product_id\"],\"limit\":201}"))
                .as("如果 201 也被放行 ⇒ 上界根本没在跑").isEqualTo(3);
        assertThat(rows()).as("这一发拒了 ⇒ 恰好 +1").isEqualTo(1);
    }

    /** 发送一次查询，回 `{gate, rowCount}`：`gate` = `rejectedGate`（没被拒时 -1）。 */
    private Map<String, Object> callAndRows(String json) throws Exception {
        MvcResult res = mockMvc.perform(post(URL)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Mall-Internal-Token", TOKEN)
                .content(json)).andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        Map<String, Object> out = new LinkedHashMap<>();
        JsonNode gate = data.path("rejectedGate");
        out.put("gate", gate.isMissingNode() || gate.isNull() ? -1 : gate.asInt());
        out.put("rowCount", data.path("rowCount").isMissingNode() ? null : data.path("rowCount").asInt());
        JsonNode reason = data.path("reason");
        out.put("reason", reason.isMissingNode() || reason.isNull() ? null : reason.asText());
        return out;
    }

    /**
     * 验证「5s 查询超时」：超时由 JDBC 的 {@code setQueryTimeout(5)} 掐断，端点把它映射成
     * {@code rejectedGate=3} 且 reason 含「超时」。
     *
     * <p>闸门只放白名单视图且 {@code limit ≤ 200}，正常查询永远很快；本用例的办法是临时把
     * 白名单里那片视图换成"每行都要烧 CPU"的定义——{@code BENCHMARK(N, …)} 让
     * 「只取 5 行」不再是「快」的理由（{@code LIMIT 5} 救不了它）。
     *
     * <p>视图定义在 {@code finally} 里逐字还原（用 {@code SHOW CREATE VIEW} 取原文再写回）——
     * 本类其他用例还要用它取真数据。若某次运行里 MySQL 拒绝在视图里用 {@code BENCHMARK}，
     * 本用例会失败且视图仍被还原，这是环境限制，如实失败即可。
     */
    @Test
    void slowStatementHitsTheFiveSecondTimeout() throws Exception {
        assertThat(rows()).as("前置：夹具已清干净").isZero();
        String original = showCreateView("v_ai_product_overview");
        try {
            try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
                s.executeUpdate("CREATE OR REPLACE VIEW v_ai_product_overview AS "
                        + "SELECT BENCHMARK(300000000, MD5('x')) AS product_id");
            }
            Map<String, Object> r = callAndRows(
                    "{\"view\":\"v_ai_product_overview\",\"columns\":[\"product_id\"],\"limit\":5}");
            assertThat(r.get("gate")).as("超时在端点上映射成闸门③").isEqualTo(3);
            assertThat((String) r.get("reason")).as("要与「limit 超上界」那条区分开").contains("超时");
            assertThat(rows()).as("超时同样是拒绝 ⇒ 留痕恰好 +1").isEqualTo(1);
        } finally {
            try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
                // 必须加 OR REPLACE：SHOW CREATE VIEW 回的是 CREATE ALGORITHM=… VIEW …，
                // 直接执行会报 Table 'v_ai_product_overview' already exists（第一版就是这么失败的）；
                // 还原失败还会把下一个用例拖挂：它拿到的还是那张慢视图，也会超时。
                s.executeUpdate(original.replaceFirst("(?i)^CREATE\\s+", "CREATE OR REPLACE "));
            }
        }
    }

    private String showCreateView(String view) throws SQLException {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SHOW CREATE VIEW " + view)) {
            assertThat(rs.next()).as("视图应在夹具里（upgrade-t57.sql 建的）").isTrue();
            return rs.getString("Create View");
        }
    }

    @Test
    void requestsThatNeverReachTheGateDoNotWrite() throws Exception {
        assertThat(rows()).isZero();

        // 对照 1：错凭据 ⇒ 拦截器 401，闸门一次都没跑
        MvcResult denied = mockMvc.perform(post(URL)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Mall-Internal-Token", "totally-wrong")
                .content("{\"view\":\"pms_member\",\"columns\":[\"id\"],\"limit\":5}")).andReturn();
        assertThat(denied.getResponse().getStatus()).as("内部凭据错 ⇒ 真 401").isEqualTo(401);
        assertThat(rows()).as("没进闸门 ⇒ 不增行（+1 不是「打这个 URL 就记」）").isZero();

        // 对照 2：非法 JSON ⇒ Spring 400，控制器没被执行
        MvcResult badJson = mockMvc.perform(post(URL)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Mall-Internal-Token", TOKEN)
                .content("{not json")).andReturn();
        assertThat(badJson.getResponse().getStatus()).as("非法 JSON ⇒ 400").isEqualTo(400);
        assertThat(rows()).as("没进控制器 ⇒ 不增行").isZero();

        // 对照：凭据对了、对象合法 ⇒ 立刻 +1（证明上面那个 0 是"没触发"，不是"表不计数"）
        assertThat(callAndGate("{\"view\":\"pms_member\",\"columns\":[\"id\"],\"limit\":5}")).isEqualTo(1);
        assertThat(rows()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ helpers

    /** 发送一次查询，返回响应体里的 {@code data.rejectedGate}（不是拒绝时返回 -1）。 */
    private int callAndGate(String json) throws Exception {
        MvcResult res = mockMvc.perform(post(URL)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Mall-Internal-Token", TOKEN)
                .content(json)).andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
        JsonNode gate = body.path("data").path("rejectedGate");
        return gate.isMissingNode() || gate.isNull() ? -1 : gate.asInt();
    }

    private int rows() throws SQLException {
        return Integer.parseInt(queryStrings(
                "SELECT CAST(COUNT(*) AS CHAR) FROM ums_risk_event WHERE event_type='ai_text2sql'").get(0));
    }

    private List<String> queryStrings(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    private void deleteAiText2SqlRows() throws SQLException {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM ums_risk_event WHERE event_type='ai_text2sql'");
        }
    }
}
