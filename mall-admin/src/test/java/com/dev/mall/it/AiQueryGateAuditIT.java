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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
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

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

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

        // 四道闸门各一发。闸门②必然拒（只读账号未配）—— 这一格恰好也把"没配就不回落主账号"量到了。
        int[] gates = {
                callAndGate("{\"view\":\"pms_member\",\"columns\":[\"id\"],\"limit\":5}"),          // ① 视图不在白名单
                callAndGate("{\"view\":\"v_ai_product_overview\",\"columns\":[\"product_id\"],\"limit\":5}"), // ② 只读账号未配
                callAndGate("{\"view\":\"v_ai_product_overview\",\"columns\":[\"product_id\"],\"limit\":201}"), // ③ limit 超上界
                callAndGate("{\"view\":\"v_ai_product_overview\",\"columns\":[\"member_phone\"],\"limit\":5}"), // ④ 脱敏黑名单
        };

        assertThat(gates).as("四发各自的 rejectedGate（逐发点名，不是「有个数就行」）")
                .containsExactly(1, 2, 3, 4);
        assertThat(rows()).as("每一发拒绝恰好一行").isEqualTo(4);

        // 留痕的形状：类型/来源/处置，以及 detail 里记的是**规则**不是原始输入
        List<String> detail = queryStrings(
                "SELECT CONCAT(event_type,'|',source,'|',action,'|',JSON_UNQUOTE(JSON_EXTRACT(detail,'$.gate'))) "
                        + "FROM ums_risk_event WHERE event_type='ai_text2sql' ORDER BY id");
        assertThat(detail).containsExactly(
                "ai_text2sql|mall-ai|block|1",
                "ai_text2sql|mall-ai|block|2",
                "ai_text2sql|mall-ai|block|3",
                "ai_text2sql|mall-ai|block|4");

        // 🔴 detail 只装**白名单字段** —— 断言用"键恰好是这三个"，而不是黑名单式地数有没有敏感词。
        //    ⚠️ 第一版我拿 `doesNotContain("member_phone")` 当"原始输入没进审计面"，那条**是错的**：
        //    视图名与**命中的列名**本来就该进 detail（卡上写的是"记命中规则 + 视图名"），
        //    而"原始输入"指的是用户那句话 —— 本 IT 的请求里压根没有。改用键白名单后它才是可证伪的：
        //    将来谁往 detail 里多塞一个键（比如 rawQuestion），这条会立刻红。
        List<String> details = queryStrings(
                "SELECT CAST(detail AS CHAR) FROM ums_risk_event WHERE event_type='ai_text2sql' ORDER BY id");
        assertThat(details).hasSize(4).allSatisfy(d -> {
            List<String> names = new ArrayList<>();
            objectMapper.readTree(d).fieldNames().forEachRemaining(names::add);
            assertThat(names).containsExactlyInAnyOrder("gate", "reason", "view");
        });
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
