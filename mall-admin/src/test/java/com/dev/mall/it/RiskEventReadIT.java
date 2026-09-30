package com.dev.mall.it;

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
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 批76 · A6.1 下游：`ums_risk_event` **读口**的真表真 HTTP 读数（FA4「SQL 拒绝态 / 审计留痕」两面板的输入）。
 *
 * <p>🔴 为什么非要有这一类：{@code RiskEventDao.selectList} 是**手写 SQL**，而 mall-admin **没开**
 * {@code map-underscore-to-camel-case} —— 少写一个别名，MyBatis 只会把那个属性**静默映射成 null**，
 * 门禁一条都不会红（批76a 的 `PmsCommentAiListDao` 就是为同一条教训立的 IT）。所以这里量的是
 * 「手写 SQL ↔ `RiskEvent` 结果类」这两件事的真行为。
 *
 * <p>本类刻意 import {@link AdminItAuthSeam}：读口落在**后台登录态**下（{@code /risk/**}），
 * 这与写口（`/internal/**`，只要内部凭据）是**两条不同的鉴权面** —— 后者由 {@code AiQueryGateAuditIT} 证。
 * 🔴 这也是一个刻意的契约：内部凭据**进不了浏览器产物**，所以给运营看的页只能走登录态。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b76-risk-read-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class)
class RiskEventReadIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b76r-" + UUID.randomUUID();
    private static final String INTERNAL_TOKEN = "it-b76-risk-read-placeholder-not-a-secret";
    /** 997_4xx 段：本仓 IT 保留段的下一段（997_3xx 归评价 AI 那条）。 */
    private static final long PRODUCT_ID = 997_401L;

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
    void fixture() throws SQLException {
        clean();
        // 两条 AI 查询拒绝（「SQL 拒绝态」面板的数据源）+ 一条秒杀风控（「审计留痕」面板的）
        insert("ai_text2sql", 3, "block", "{\"gate\": 3, \"view\": \"v_ai_product_overview\", \"reason\": \"limit 超上界\"}");
        insert("ai_text2sql", 4, "block", "{\"gate\": 4, \"view\": \"v_ai_product_overview\", \"reason\": \"命中黑名单\"}");
        insert("seckill", 2, "block", "{\"rule\": \"MEMBER_DISABLED\", \"productId\": 997401}");
    }

    @AfterEach
    void cleanAfter() throws SQLException {
        clean();
    }

    @Test
    @DisplayName("按类型过滤：两面板各取各的，且**每一列都要能读出来**（手写 SQL + 无驼峰映射 ⇒ 少一个别名就静默 null）")
    void filtersByTypeAndEveryColumnSurvivesTheAliasing() throws Exception {
        JsonNode ai = list("ai_text2sql", 1, 10);
        assertThat(ai.path("total").asInt()).isEqualTo(2);
        JsonNode first = ai.path("list").get(0);
        // 🔴 逐列非空/等值 —— 这一条就是「别名写全了」的证据；少任何一个，对应项会静默变 null。
        assertThat(first.path("eventType").asText()).isEqualTo("ai_text2sql");
        assertThat(first.path("source").asText()).isEqualTo("mall-ai");
        assertThat(first.path("action").asText()).isEqualTo("block");
        assertThat(first.path("riskLevel").asInt()).isEqualTo(4);          // 第二行（id 大 ⇒ 排在前）
        assertThat(first.path("productId").asLong()).isEqualTo(PRODUCT_ID);
        assertThat(first.path("id").asLong()).isGreaterThan(0);
        assertThat(first.path("handled").asInt()).isZero();
        assertThat(first.path("createTime").isNull()).as("createTime 不许是 null（时间列漏别名最容易中招）").isFalse();
        assertThat(first.path("detail").asText()).contains("命中黑名单");

        JsonNode seckill = list("seckill", 1, 10);
        assertThat(seckill.path("total").asInt()).isEqualTo(1);
        assertThat(seckill.path("list").get(0).path("detail").asText()).contains("MEMBER_DISABLED");
    }

    @Test
    @DisplayName("不传类型 = 全部（运维排查用），且分页 total 与页大小各自对得上")
    void withoutTypeReturnsEverythingAndPagingHolds() throws Exception {
        assertThat(list(null, 1, 10).path("total").asInt()).isEqualTo(3);

        JsonNode page1 = list(null, 1, 1);
        assertThat(page1.path("total").asInt()).as("🔴 total 要的是**总数**，不是当前页条数").isEqualTo(3);
        assertThat(page1.path("pageNum").asInt()).isEqualTo(1);
        assertThat(page1.path("pageSize").asInt()).isEqualTo(1);
        assertThat(page1.path("list").size()).isEqualTo(1);

        JsonNode page2 = list(null, 2, 1);
        assertThat(page2.path("list").size()).isEqualTo(1);
        assertThat(page2.path("list").get(0).path("id").asLong())
                .as("第二页必须换了一条（按 id DESC）")
                .isNotEqualTo(page1.path("list").get(0).path("id").asLong());
    }

    @Test
    @DisplayName("handled 过滤：首页那条「未处理风控事件」计数用的就是它（不传 = 不限）")
    void filtersByHandled() throws Exception {
        try (Connection c = conn(); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE ums_risk_event SET handled = 1 WHERE product_id = " + PRODUCT_ID
                    + " AND event_type = 'seckill'");
        }
        assertThat(list(null, null, 1, 10).path("total").asInt()).as("不传 = 不限").isEqualTo(3);
        assertThat(list(null, 0, 1, 10).path("total").asInt()).as("未处理").isEqualTo(2);
        assertThat(list(null, 1, 1, 10).path("total").asInt()).as("已处理").isEqualTo(1);
        // 两个筛选是 **AND**（同时给 eventType 与 handled）
        assertThat(list("ai_text2sql", 0, 1, 10).path("total").asInt()).isEqualTo(2);
        assertThat(list("seckill", 0, 1, 10).path("total").asInt()).as("那条已被置成已处理").isZero();
    }

    @Test
    @DisplayName("鉴权面：读口走**后台登录态**（200），换个 /internal 前缀则浏览器走不通（401）、内部凭据下也没有这条路（404）")
    void readEndpointLivesBehindTheAdminLoginNotTheInternalPrefix() throws Exception {
        // 正面：/risk/event/list 在后台登录态下 200（登录态由 AdminItAuthSeam 提供）
        assertThat(mockMvc.perform(get("/risk/event/list")).andReturn().getResponse().getStatus()).isEqualTo(200);

        // 反面①：同样的后缀换 /internal 前缀、**不带内部凭据** ⇒ 真 401
        //   （🔴 这是「内部凭据进不了浏览器产物」那条契约的可执行形式：浏览器永远过不了这一跳）
        MvcResult noToken = mockMvc.perform(get("/internal/risk/event/list")).andReturn();
        assertThat(noToken.getResponse().getStatus())
                .as("⚠️ 是 401 不是 404 —— /internal/** 由内部凭据拦截器守着，请求到不了路由")
                .isEqualTo(401);

        // 反面②：带上内部凭据 ⇒ 才轮到路由说话，而这条路由不存在 ⇒ 404（证明读口**没有**内部前缀版本）
        MvcResult withToken = mockMvc.perform(get("/internal/risk/event/list")
                .header("X-Mall-Internal-Token", INTERNAL_TOKEN)).andReturn();
        assertThat(withToken.getResponse().getStatus()).as("读口不该有 /internal 版本").isEqualTo(404);
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode list(String eventType, int pageNum, int pageSize) throws Exception {
        return list(eventType, null, pageNum, pageSize);
    }

    private JsonNode list(String eventType, Integer handled, int pageNum, int pageSize) throws Exception {
        String url = "/risk/event/list?pageNum=" + pageNum + "&pageSize=" + pageSize
                + (eventType == null ? "" : "&eventType=" + eventType)
                + (handled == null ? "" : "&handled=" + handled);
        MvcResult res = mockMvc.perform(get(url)).andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).as("业务码").isEqualTo(200);
        return body.path("data");
    }

    private static void insert(String eventType, int riskLevel, String action, String detail) throws SQLException {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ums_risk_event (event_type, source, risk_level, action, detail, product_id, create_time, handled)"
                        + " VALUES (?, 'mall-ai', ?, ?, ?, ?, NOW(), 0)")) {
            ps.setString(1, eventType);
            ps.setInt(2, riskLevel);
            ps.setString(3, action);
            ps.setString(4, detail);
            ps.setLong(5, PRODUCT_ID);
            ps.execute();
        }
    }

    private static void clean() throws SQLException {
        try (Connection c = conn(); Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM ums_risk_event WHERE product_id = " + PRODUCT_ID);
        }
    }

    private static Connection conn() throws SQLException {
        return DriverManager.getConnection(AdminItMiddleware.jdbcUrl(),
                AdminItMiddleware.username(), AdminItMiddleware.password());
    }
}
