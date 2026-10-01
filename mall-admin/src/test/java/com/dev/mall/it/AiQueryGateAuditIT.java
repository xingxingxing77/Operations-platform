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
 * 批76 · A6.1 **判据⑤「闸门拒绝必定留痕」** 的真表真 HTTP 读数。
 *
 * <p>判据⑤ 的原话是「上面每一发拒绝 ⇒ {@code ums_risk_event} <b>恰好 +1 行</b>且
 * {@code event_type='ai_text2sql'}；🔴 <b>阳性对照</b>：放行那几发 ⇒ 该表不增行」。
 *
 * <p>🔴 本批**没有**只读账号 ⇒ 闸门②必然拒，所以「放行 ⇒ 不增行」那一半**此刻造不出来**。
 * 用两条**同仪器的阴性对照**顶上，而不是把那一格写成"通过"：
 * <ol>
 *   <li>{@code /internal/ai/query} 收到<b>错凭据</b> ⇒ 拦截器 401，**根本没进闸门** ⇒ 不增行；</li>
 *   <li>收到<b>非法 JSON</b> ⇒ Spring 400，**根本没进控制器** ⇒ 不增行。</li>
 * </ol>
 * 两条合起来证的是「+1 来自闸门判定，不是"凡是打这个 URL 就记一笔"」。<br>
 * 🟡 「闸门全过 ⇒ 不增行」要等只读账号建好，恢复后第一条命令写在
 * {@code logs/2026-09-30-批76-A6.1四道闸门与本地风控-三条判据留待IT.md} §三分法。
 *
 * <p>🔴 本类刻意<b>不</b> import {@code AdminItAuthSeam}：{@code /internal/**} 在
 * {@code AdminAuthWebConfig} 的放行名单里 ⇒ 「只有内部凭据、不需要后台登录态」本身就是被测契约的一部分。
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

    // 🔴 闸门② 的只读账号：**本类自己在容器里建一个**（`CREATE USER` + 只授 SELECT）。理由：
    //    产品面的只读账号是部署件（归用户/DBA，卡上也这么写照），但**容器是夹具自己的东西** ——
    //    没有它，「闸门②过了会怎样」（判据④ 的放行格 / 判据⑤ 的「放行 ⇒ 不增行」阳性对照）永远造不出来，
    //    那两格只能一直是 🟡。夹具名带 `it_` 前缀，且这些容器是一次性的（run 完即回收）。
    private static final String READONLY_USER = "it_ai_ro";
    private static final String READONLY_PASSWORD = "it-ai-ro-" + UUID.randomUUID();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        // 🔴 建只读账号必须排在 `start()` **之后** —— 容器没起时 `getMappedPort()` 会抛
        //    「Mapped port can only be obtained after the container is started」（第一版写成 @BeforeAll 就是这么红的）。
        provisionReadOnlyAccount();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
        // 闸门②（只读账号）：指到**同一个容器**，但用本类自己建的只读账号 —— 主数据源一个字节不碰。
        registry.add("mall.ai.query.readonly-url", AdminItMiddleware::jdbcUrl);
        registry.add("mall.ai.query.readonly-username", () -> READONLY_USER);
        registry.add("mall.ai.query.readonly-password", () -> READONLY_PASSWORD);
    }

    /**
     * 在夹具容器里建只读账号（幂等）—— 这是**夹具的自建件**，产品面的只读账号仍归用户/DBA。
     * 授权面只给 `SELECT`，且限定在夹具当前库上（`DATABASE()`）。
     */
    /**
     * 用 **root** 建只读账号 —— 夹具里的 app 账号（`mall_it`）**没有 `CREATE USER` 权限**（第一版拿它建，
     * 报 `Access denied; you need … the CREATE USER privilege(s)`）。root 口令由 Testcontainers 的
     * `MySQLContainer` 定，不同版本取值不同 ⇒ 这里按候选表试，⛔ 不因为试不通就退回"用主账号当只读账号"
     * （那等于把闸门②做成不存在）。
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

        // 🔴 2026-10-01 批102 起：闸门②**已有只读账号**（本类在夹具容器里自建）⇒ 它不再「必然拒」。
        //    所以这里只发**会拒**的三道（①③④）；「闸门②过了会怎样」移到下面两个用例去量（判据④ 的放行格 + 判据⑤ 的阳性对照）。
        int[] gates = {
                callAndGate("{\"view\":\"pms_member\",\"columns\":[\"id\"],\"limit\":5}"),          // ① 视图不在白名单
                callAndGate("{\"view\":\"v_ai_product_overview\",\"columns\":[\"product_id\"],\"limit\":201}"), // ③ limit 超上界
                callAndGate("{\"view\":\"v_ai_product_overview\",\"columns\":[\"member_phone\"],\"limit\":5}"), // ④ 脱敏黑名单
        };

        assertThat(gates).as("三发各自的 rejectedGate（逐发点名，不是「有个数就行」）")
                .containsExactly(1, 3, 4);
        assertThat(rows()).as("每一发拒绝恰好一行").isEqualTo(3);

        // 留痕的形状：类型/来源/处置，以及 detail 里记的是**规则**不是原始输入
        List<String> detail = queryStrings(
                "SELECT CONCAT(event_type,'|',source,'|',action,'|',JSON_UNQUOTE(JSON_EXTRACT(detail,'$.gate'))) "
                        + "FROM ums_risk_event WHERE event_type='ai_text2sql' ORDER BY id");
        assertThat(detail).containsExactly(
                "ai_text2sql|mall-ai|block|1",
                "ai_text2sql|mall-ai|block|3",
                "ai_text2sql|mall-ai|block|4");

        // 🔴 detail 只装**白名单字段** —— 断言用"键恰好是这三个"，而不是黑名单式地数有没有敏感词。
        //    ⚠️ 第一版我拿 `doesNotContain("member_phone")` 当"原始输入没进审计面"，那条**是错的**：
        //    视图名与**命中的列名**本来就该进 detail（卡上写的是"记命中规则 + 视图名"），
        //    而"原始输入"指的是用户那句话 —— 本 IT 的请求里压根没有。改用键白名单后它才是可证伪的：
        //    将来谁往 detail 里多塞一个键（比如 rawQuestion），这条会立刻红。
        List<String> details = queryStrings(
                "SELECT CAST(detail AS CHAR) FROM ums_risk_event WHERE event_type='ai_text2sql' ORDER BY id");
        assertThat(details).hasSize(3).allSatisfy(d -> {
            List<String> names = new ArrayList<>();
            objectMapper.readTree(d).fieldNames().forEachRemaining(names::add);
            assertThat(names).containsExactlyInAnyOrder("gate", "reason", "view");
        });
    }

    /**
     * 🔴 **判据④ 的放行那两格**（2026-10-01 批102 补齐）：闸门② 有了只读账号之后，
     * 「合法对象放行」与「`limit=200` **正好上界**放行」才第一次有承载体 —— 这两格此前一直标 🟡。
     * 同一条也顺手把**判据⑤ 缺的那半阳性对照**（「放行 ⇒ `ums_risk_event` 不增行」）量到了。
     */
    @Test
    void whitelistedQueryPassesGateTwoAndReturnsRows() throws Exception {
        assertThat(rows()).as("前置：夹具已清干净").isZero();

        Map<String, Object> ok = callAndRows("{\"view\":\"v_ai_product_overview\",\"columns\":[\"product_id\"],\"limit\":5}");
        assertThat(ok.get("gate")).as("闸门②过了 ⇒ 不该再回 rejectedGate").isEqualTo(-1);
        assertThat((Integer) ok.get("rowCount")).as("真从视图取回行（视图由夹具的 upgrade-t57.sql 建）").isNotNull();
        assertThat(rows()).as("🔴 判据⑤ 的阳性对照：**放行 ⇒ 不增行**").isZero();

        // 判据④ 的另一半：`limit` **正好** 上界 200 ⇒ 放行（⛔ 不是截断到 200、也不是拒）
        Map<String, Object> atBound = callAndRows("{\"view\":\"v_ai_product_overview\",\"columns\":[\"product_id\"],\"limit\":200}");
        assertThat(atBound.get("gate")).as("limit=200 是**上界**，必须放行").isEqualTo(-1);
        assertThat(rows()).as("放行不发留痕").isZero();

        // 🔴 阳性对照（防「两条都被放行」这种恒真）：201 与 200 只差 1 ⇒ 必须拒在闸门③
        assertThat(callAndGate("{\"view\":\"v_ai_product_overview\",\"columns\":[\"product_id\"],\"limit\":201}"))
                .as("如果 201 也被放行 ⇒ 上界根本没在跑").isEqualTo(3);
        assertThat(rows()).as("这一发拒了 ⇒ 恰好 +1").isEqualTo(1);
    }

    /** 发一发查询，回 `{gate, rowCount}`：`gate` = `rejectedGate`（没被拒时 -1）。 */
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
     * 🔴 **判据④ 的「5s 超时」那一格**（2026-10-01 批103）。
     *
     * <p>为什么之前造不出来：闸门只放白名单视图 + `limit ≤ 200` ⇒ 正常查询**永远很快**。
     * 本用例的办法是**临时把白名单里那片视图换成"每行都要烧 CPU"的定义** —— `BENCHMARK(N, …)` 让
     * 「只取 5 行」不再是「快」的理由（`LIMIT 5` 救不了它），于是 5s 到点由 JDBC 的
     * {@code setQueryTimeout(5)} 掐断 ⇒ 端点把它映射成 **`rejectedGate=3` + reason 含「超时」**。
     *
     * <p>🔴 视图定义在 `finally` 里**逐字还原**（`SHOW CREATE VIEW` 取原文再写回）—— 本类别的用例还要用它取真行。
     * ⚠️ 若某次运行里 MySQL 拒绝「视图里放 `BENCHMARK`」，本用例会红且**视图仍被还原**；那一格就该老实标 🟡（⛔ 不硬凑）。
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
                // 🔴 必须 `OR REPLACE` —— `SHOW CREATE VIEW` 回的是 `CREATE ALGORITHM=… VIEW …`，
                //    直接执行会报 `Table 'v_ai_product_overview' already exists`（第一版就是这么红的，
                //    而且**还原失败会把下一个用例拖红**：它拿到的还是那张慢视图 ⇒ 也超时）。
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

        // 阳性对照：凭据对了、对象合法 ⇒ 立刻 +1（证明上面那个 0 是"没触发"，不是"表不计数"）
        assertThat(callAndGate("{\"view\":\"pms_member\",\"columns\":[\"id\"],\"limit\":5}")).isEqualTo(1);
        assertThat(rows()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ helpers

    /** 发一发查询，返回响应体里的 {@code data.rejectedGate}（不是拒绝时返回 -1）。 */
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
