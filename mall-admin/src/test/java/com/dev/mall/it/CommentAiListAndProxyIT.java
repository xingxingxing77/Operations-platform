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
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 批76a · admin 评价列表带 `ai_*` 六列 + 重分析代理的**真表真 HTTP**读数。
 *
 * <p>🔴 为什么非要有这一类：{@code PmsCommentAiListDao} 是**手写 SQL**（MBG 的模型没有 T-54 那六列），
 * 而 mall-admin 没开 {@code map-underscore-to-camel-case} —— 少写一个别名，MyBatis 只会把那个字段
 * **静默映射成 null**，门禁一条都不会红。所以这里量的正是"手写 SQL ↔ 结果类"这两件事的真行为：
 * 六列**逐字**对得上、老字段一个没少、分页/过滤口径没变。
 *
 * <p>夹具用 997_3xx 段（本仓 IT 保留段）。造的两行刻意覆盖**两种 null 语义**：
 * 997_301 = 分析正常（六列都有值）；997_302 = **分析过但没分析成**（`ai_analyze_time` 有值、结论列为空）。
 * 前端就是靠这个分三态，⛔ 不许把后者渲染成"中性"。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b76a-comment-ai-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // 业务判据要带登录态；本类的 401 那一格自己显式换掉 Authorization
class CommentAiListAndProxyIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b76a-" + UUID.randomUUID();
    private static final long PRODUCT_ID = 997_301L;
    private static final long COMMENT_OK = 997_330L;
    private static final long COMMENT_BROKEN = 997_331L;
    private static final long COMMENT_PLAIN = 997_332L;      // 从未分析（ai_analyze_time 也是 null）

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
    void fixture() throws Exception {
        removeFixtures();
        update("INSERT INTO pms_comment (id, product_id, member_id, order_item_id, member_nick_name, product_name,"
                        + " star, member_ip, create_time, show_status, content, ai_sentiment, ai_aspects,"
                        + " ai_keywords, ai_quality, ai_model, ai_analyze_time) VALUES ("
                        + COMMENT_OK + ", " + PRODUCT_ID + ", 998999001, 997401, 'IT-昵称', 'IT-商品-降噪耳机',"
                        + " 5, '127.0.0.1', '2026-09-30 01:00:00', 1, 'IT-正文-续航和降噪都不错',"
                        + " 'positive', '[\"续航\",\"降噪\"]', '续航,降噪', 88, 'step-3.5-flash',"
                        + " '2026-09-30 01:02:03')",
                // 「分析过但没分析成」：时间有值、结论全空 —— 这是模型 429/超时/内容不合规那一支的形态
                "INSERT INTO pms_comment (id, product_id, member_id, order_item_id, member_nick_name, product_name,"
                        + " star, create_time, show_status, content, ai_analyze_time) VALUES ("
                        + COMMENT_BROKEN + ", " + PRODUCT_ID + ", 998999001, 997402, 'IT-昵称-B', 'IT-商品-降噪耳机',"
                        + " 1, '2026-09-30 01:01:00', 1, 'IT-正文-只写了两个字', '2026-09-30 01:03:00')",
                // 从未分析：六列全 null
                "INSERT INTO pms_comment (id, product_id, member_id, order_item_id, member_nick_name, product_name,"
                        + " star, create_time, show_status, content) VALUES ("
                        + COMMENT_PLAIN + ", " + PRODUCT_ID + ", 998999001, 997403, 'IT-昵称-C', 'IT-商品-降噪耳机',"
                        + " 4, '2026-09-30 00:59:00', 1, 'IT-正文-还没分析过')");
    }

    @AfterEach
    void cleanup() throws Exception {
        removeFixtures();
        assertThat(countFixtures()).as("只还原自己造的行").isZero();
    }

    // ===== 判据⑤：列表那六列与库里逐字一致 + 老字段一个没少 =====

    @Test
    void listCarriesTheSixAiColumnsVerbatimAndKeepsTheOldOnes() throws Exception {
        JsonNode ok = findRow(COMMENT_OK);

        // 六列逐字比库里那份（下面 readAiColumns 是**裸 JDBC** 读的，与被测映射互不背书）
        Object[] fromDb = readAiColumns(COMMENT_OK);
        assertThat(ok.path("aiSentiment").asText(null)).isEqualTo(fromDb[0]);
        assertThat(ok.path("aiAspects").asText(null)).isEqualTo(fromDb[1]);
        assertThat(ok.path("aiKeywords").asText(null)).isEqualTo(fromDb[2]);
        assertThat(ok.path("aiQuality").asInt()).isEqualTo(88);
        assertThat(ok.path("aiModel").asText(null)).isEqualTo("step-3.5-flash");
        // ⚠️ 时间列的 JSON 形状由 Jackson 默认决定（本仓**没有**全局 date-format ⇒ `java.util.Date` 是**数值时间戳**），
        //    所以这里只断"在/不在"这一层语义，不去比一个字面格式（比了就是把测试钉死在序列化配置上）。
        assertThat(ok.path("aiAnalyzeTime").isNull()).as("分析过 ⇒ 时间列必须有值").isFalse();

        // 🔴 "只多带列"的反面：老字段一个不能少（重写 SQL 最容易在这里出事 —— 少一列就少一个属性）
        assertThat(ok.path("productName").asText()).isEqualTo("IT-商品-降噪耳机");
        assertThat(ok.path("memberNickName").asText()).isEqualTo("IT-昵称");
        assertThat(ok.path("star").asInt()).isEqualTo(5);
        assertThat(ok.path("showStatus").asInt()).isEqualTo(1);
        assertThat(ok.path("memberIp").asText()).isEqualTo("127.0.0.1");
        assertThat(ok.path("content").asText()).isEqualTo("IT-正文-续航和降噪都不错");
        assertThat(ok.path("createTime").isNull()).as("老字段 createTime 不能丢").isFalse();
    }

    @Test
    void theTwoNullShapesAreDistinguishable() throws Exception {
        JsonNode broken = findRow(COMMENT_BROKEN);
        // 「分析过但没分析成」：时间是有的、结论是空的
        assertThat(broken.path("aiAnalyzeTime").isNull()).as("分析过 ⇒ 时间有值").isFalse();
        assertThat(broken.path("aiSentiment").isNull()).as("没分析成 ⇒ 结论为空").isTrue();

        JsonNode plain = findRow(COMMENT_PLAIN);
        // 「从未分析」：连时间都没有
        assertThat(plain.path("aiAnalyzeTime").isNull()).as("从未分析 ⇒ 时间为空").isTrue();
    }

    /** 判据③ 的"坏 → 有值"在**读层**的承载体：改库再读列表，六列跟着翻（⛔ 不是接口回了 200 就算分析成功）。 */
    @Test
    void theListFollowsTheDatabaseWhenABrokenRowIsRepaired() throws Exception {
        assertThat(findRow(COMMENT_BROKEN).path("aiSentiment").isNull()
                || findRow(COMMENT_BROKEN).path("aiSentiment").asText("").isEmpty()).isTrue();

        update("UPDATE pms_comment SET ai_sentiment = 'neutral', ai_aspects = '[\"质量\"]',"
                + " ai_keywords = '质量,还行', ai_quality = 60, ai_model = 'it-model',"
                + " ai_analyze_time = '2026-09-30 01:05:00' WHERE id = " + COMMENT_BROKEN);

        JsonNode repaired = findRow(COMMENT_BROKEN);
        assertThat(repaired.path("aiSentiment").asText()).isEqualTo("neutral");
        assertThat(repaired.path("aiAspects").asText()).isEqualTo("[\"质量\"]");
        assertThat(repaired.path("aiQuality").asInt()).isEqualTo(60);
        assertThat(repaired.path("aiModel").asText()).isEqualTo("it-model");
    }

    // ===== 判据①：代理口的登录态（匿名 401 / 带态 200） =====

    @Test
    void proxyRejectsAnonymousWithReal401() throws Exception {
        MvcResult denied = mockMvc.perform(post("/comment/" + COMMENT_OK + "/ai-reanalyze")
                        // 显式塞一个坏 token：seam 的 defaultRequest 只在头缺失时补，这里要的是"没登录态"那一侧
                        .header("Authorization", "Bearer not-a-real-admin-token"))
                .andReturn();
        assertThat(denied.getResponse().getStatus()).isEqualTo(401);
        assertThat(denied.getResponse().getContentAsString()).contains("缺少后台登录态");

        // 阳性对照：同一条路径带真会话 ⇒ 200（否则上面那条可能只是"路径写错了也 401"之类的恒真）
        MvcResult accepted = mockMvc.perform(post("/comment/" + COMMENT_OK + "/ai-reanalyze")).andReturn();
        assertThat(accepted.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data");
        assertThat(data.path("accepted").asBoolean()).isTrue();
        assertThat(data.path("status").asText()).isEqualTo("submitted");
    }

    // ===== 夹具 =====

    private JsonNode findRow(long commentId) throws Exception {
        MvcResult result = mockMvc.perform(get("/comment/list")
                        .param("productId", String.valueOf(PRODUCT_ID))
                        .param("pageSize", "20"))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode list = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("list");
        for (JsonNode row : list) {
            if (row.path("id").asLong() == commentId) {
                return row;
            }
        }
        throw new AssertionError("列表里没找到夹具行 " + commentId + "，实得 " + list);
    }

    /** 裸 JDBC 读那六列 —— 与被测映射互不背书（否则"映射坏了"与"夹具坏了"会互相顶罪）。 */
    private Object[] readAiColumns(long commentId) throws Exception {
        try (Connection c = AdminItMiddleware.connect();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT ai_sentiment, ai_aspects, ai_keywords FROM pms_comment WHERE id = ?")) {
            ps.setLong(1, commentId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return new Object[]{rs.getString(1), rs.getString(2), rs.getString(3)};
            }
        }
    }

    private void removeFixtures() throws Exception {
        update("DELETE FROM pms_comment WHERE id IN (" + COMMENT_OK + "," + COMMENT_BROKEN + "," + COMMENT_PLAIN + ")");
    }

    private int countFixtures() throws Exception {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM pms_comment WHERE id IN ("
                     + COMMENT_OK + "," + COMMENT_BROKEN + "," + COMMENT_PLAIN + ")")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private void update(String... sqls) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            for (String sql : sqls) {
                s.execute(sql);
            }
        }
    }
}
