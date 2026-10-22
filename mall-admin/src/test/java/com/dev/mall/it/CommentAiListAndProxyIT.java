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
 * admin 评价列表的 {@code ai_*} 列（含第七列 {@code ai_suspicion}）与 AI 重分析代理口的真表真 HTTP 集成测试。
 *
 * <p>为什么需要这一类：{@code PmsCommentAiListDao} 是手写 SQL（MBG 生成的模型没有这些 ai_ 列），
 * 而 mall-admin 没开 {@code map-underscore-to-camel-case} —— SQL 里少写一个列别名，MyBatis 会把那个字段
 * <b>静默映射成 null</b>，而且没有任何断言会因此变红。所以这里量的是"手写 SQL ↔ 结果字段"的真实行为：
 * 各列的值与库里逐字一致、老字段一个没少、分页/过滤行为不变。
 *
 * <p>夹具用 997_3xx 段（本项目的 IT 保留段）。造的行刻意覆盖"有没有分析结论"的几种形态：
 * 分析正常（{@code ai_suspicion} = 'normal'，即"判过了、看不出可疑"）；
 * 分析过但没分析成（{@code ai_analyze_time} 有值、结论列为空）；
 * 从未分析 ⇒ {@code ai_suspicion} 必须是 NULL = 没判定，读面不许替它补成 normal。
 * 前端靠这些形态区分展示，不许把"没判定"渲染成"中性"。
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
@Import(AdminItAuthSeam.class) // 业务用例要带登录态；本类的 401 用例自己显式换掉 Authorization
class CommentAiListAndProxyIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b76a-" + UUID.randomUUID();
    private static final long PRODUCT_ID = 997_301L;
    private static final long COMMENT_OK = 997_330L;
    private static final long COMMENT_BROKEN = 997_331L;
    private static final long COMMENT_PLAIN = 997_332L;      // 从未分析（ai_analyze_time 也是 null）

    /** 品牌计数与「按品牌筛评价」用例的夹具评价行（挂在真种子商品上，因为品牌归属要看 {@code pms_product.brand_id}）。 */
    private static final long BRAND_COMMENT_SHOWN = 997_340L;
    private static final long BRAND_COMMENT_HIDDEN = 997_341L;
    private static final long BRAND_COMMENT_OTHER_BRAND = 997_342L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private com.dev.mall.service.PmsBrandService brandService;
    @Autowired
    private com.dev.mall.service.PmsCommentService commentService;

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
                        + " ai_keywords, ai_quality, ai_model, ai_analyze_time, ai_suspicion) VALUES ("
                        + COMMENT_OK + ", " + PRODUCT_ID + ", 998999001, 997401, 'IT-昵称', 'IT-商品-降噪耳机',"
                        + " 5, '127.0.0.1', '2026-09-30 01:00:00', 1, 'IT-正文-续航和降噪都不错',"
                        + " 'positive', '[\"续航\",\"降噪\"]', '续航,降噪', 88, 'step-3.5-flash',"
                        + " '2026-09-30 01:02:03', 'normal')",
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

    // ===== 列表的 ai 列与库里逐字一致 + 老字段一个没少 =====

    @Test
    void listCarriesTheSevenAiColumnsVerbatimAndKeepsTheOldOnes() throws Exception {
        JsonNode ok = findRow(COMMENT_OK);

        // 七列与库里逐字比对（readAiColumns 用裸 JDBC 直读，与被测的 MyBatis 映射互相独立）
        Object[] fromDb = readAiColumns(COMMENT_OK);
        assertThat(ok.path("aiSentiment").asText(null)).isEqualTo(fromDb[0]);
        assertThat(ok.path("aiAspects").asText(null)).isEqualTo(fromDb[1]);
        assertThat(ok.path("aiKeywords").asText(null)).isEqualTo(fromDb[2]);
        assertThat(ok.path("aiQuality").asInt()).isEqualTo(88);
        assertThat(ok.path("aiModel").asText(null)).isEqualTo("step-3.5-flash");
        // 第七列：除"与库里一致"外还要断字面量 —— 少写别名时 MyBatis 静默给 null，
        // 「两边都是 null」的比较发现不了这种缺失；字面量 normal 才是"别名映射真的在"的证据。
        assertThat(ok.path("aiSuspicion").asText(null)).isEqualTo(fromDb[3]);
        assertThat(ok.path("aiSuspicion").asText(null))
                .as("读面必须把 ai_suspicion 起别名映射成 aiSuspicion").isEqualTo("normal");
        // 时间列的 JSON 形状由 Jackson 默认行为决定（本项目没有全局 date-format ⇒ java.util.Date 序列化成数值时间戳），
        // 所以这里只断"有值/无值"这一层语义，不去比字面格式（比了就是把测试钉死在序列化配置上）。
        assertThat(ok.path("aiAnalyzeTime").isNull()).as("分析过 ⇒ 时间列必须有值").isFalse();

        // "只多带列"的反面：老字段一个不能少（重写 SQL 最容易在这里出事 —— 少一列就少一个属性）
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
        // ai_suspicion 的语义红线：NULL = 没判定；
        // 映射或读面任何一环替它补 'normal'，就是替每条评价编一个"正常"的结论。
        assertThat(plain.path("aiSuspicion").isNull()).as("没判定 ⇒ 读面回 null，不许造 normal").isTrue();
        assertThat(plain.path("aiSuspicion").asText("")).isNotEqualTo("normal");
    }

    /** "坏行修复 → 列表跟着变"在读层的验证：直接改库再读列表，各列必须跟着翻（不是接口回了 200 就算分析成功）。 */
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

    // ===== 重分析代理口的登录态（匿名 401 / 带态 200） =====

    @Test
    void proxyRejectsAnonymousWithReal401() throws Exception {
        MvcResult denied = mockMvc.perform(post("/comment/" + COMMENT_OK + "/ai-reanalyze")
                        // 显式塞一个坏 token：AdminItAuthSeam 的 defaultRequest 只在头缺失时补默认值，这里要模拟"带了无效登录态"的情形
                        .header("Authorization", "Bearer not-a-real-admin-token"))
                .andReturn();
        assertThat(denied.getResponse().getStatus()).isEqualTo(401);
        assertThat(denied.getResponse().getContentAsString()).contains("缺少后台登录态");

        // 正向对照：同一条路径带真会话 ⇒ 200（否则上面那条可能只是"路径写错了也 401"之类的恒真断言）
        MvcResult accepted = mockMvc.perform(post("/comment/" + COMMENT_OK + "/ai-reanalyze")).andReturn();
        assertThat(accepted.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data");
        assertThat(data.path("accepted").asBoolean()).isTrue();
        assertThat(data.path("status").asText()).isEqualTo("submitted");
    }

    // ===== 夹具 =====

    /**
     * 品牌的商品数/评价数与「按品牌筛评价」必须和裸 JDBC 独立重算的结果逐格相等。
     *
     * <p>为什么不写死数字：种子库里那个品牌下本来就有商品与评价（数量是数据事实），
     * 写死任何数字都会在有人补种子数据时让测试红成"看起来像代码坏了"。
     * 所以断言一律写成 <b>被测 SQL 的结果 vs 独立 SQL 的重算</b>，同一条规则、不同语句，互相独立。
     *
     * <p>三条统计规则：商品侧只算 {@code delete_status=0}；评价侧只算 {@code show_status=1}；
     * 评价必须经 {@code pms_product} 找品牌（EXISTS，不用 JOIN —— JOIN 会让分页行数虚高）。
     * 反向对照挂在别的品牌上：那条评价必须不出现在本品牌的列表/计数里，换一个 brandId 时必须出现。
     */
    @Test
    void brandCountsAndBrandScopedListReconcileWithARawRecount() throws Exception {
        long brandId = scalar("SELECT brand_id FROM pms_product WHERE brand_id IS NOT NULL AND delete_status = 0"
                + " ORDER BY id LIMIT 1");
        long otherBrandId = scalar("SELECT brand_id FROM pms_product WHERE brand_id IS NOT NULL AND brand_id <> "
                + brandId + " AND delete_status = 0 ORDER BY id LIMIT 1");
        long productOfBrand = scalar("SELECT id FROM pms_product WHERE brand_id = " + brandId
                + " AND delete_status = 0 ORDER BY id LIMIT 1");
        long productOfOther = scalar("SELECT id FROM pms_product WHERE brand_id = " + otherBrandId
                + " AND delete_status = 0 ORDER BY id LIMIT 1");

        update("INSERT INTO pms_comment (id, product_id, member_id, order_item_id, member_nick_name, product_name,"
                        + " star, create_time, show_status, content) VALUES (" + BRAND_COMMENT_SHOWN + ", "
                        + productOfBrand + ", 998999002, 997411, 'IT-b172-A', 'IT-品牌商品', 5, NOW(), 1,"
                        + " 'IT-批172-本品牌可见评价')",
                "INSERT INTO pms_comment (id, product_id, member_id, order_item_id, member_nick_name, product_name,"
                        + " star, create_time, show_status, content) VALUES (" + BRAND_COMMENT_HIDDEN + ", "
                        + productOfBrand + ", 998999002, 997412, 'IT-b172-B', 'IT-品牌商品', 5, NOW(), 0,"
                        + " 'IT-批172-本品牌被隐藏')",
                "INSERT INTO pms_comment (id, product_id, member_id, order_item_id, member_nick_name, product_name,"
                        + " star, create_time, show_status, content) VALUES (" + BRAND_COMMENT_OTHER_BRAND + ", "
                        + productOfOther + ", 998999002, 997413, 'IT-b172-C', 'IT-别品牌商品', 5, NOW(), 1,"
                        + " 'IT-批172-别品牌可见')");

        // 这个品牌下原本没有已删除的商品，夹具不补这种形状的话，把 SQL 里的 delete_status 过滤摘掉也读不出差别
        // （测试全绿只说明夹具没铺到那个分支，不代表守卫有效）。所以这里软删该品牌的一件商品（优先删不是承载评价的那件），
        // 并在 finally 逐字还原 —— 不把改过的 delete_status 留给其它用例。
        long softDeleteTarget = scalar("SELECT COALESCE(MAX(p.id), 0) FROM pms_product p WHERE p.brand_id = "
                + brandId + " AND p.delete_status = 0 AND p.id <> " + productOfBrand);
        if (softDeleteTarget == 0L) {
            softDeleteTarget = productOfBrand;
        }
        update("UPDATE pms_product SET delete_status = 1 WHERE id = " + softDeleteTarget);
        try {
        // ---- 计数：与被测 SQL 不同语句的独立重算 ----
        java.util.List<com.dev.mall.dto.PmsBrandCount> counts =
                brandService.countProductsAndComments(java.util.List.of(brandId));
        assertThat(counts).hasSize(1);
        assertThat(counts.get(0).getBrandId()).isEqualTo(brandId);
        assertThat(counts.get(0).getProductCount()).as("商品数口径：该品牌下 delete_status=0")
                .isEqualTo(scalar("SELECT COUNT(*) FROM pms_product WHERE brand_id = " + brandId
                        + " AND delete_status = 0"));
        assertThat(counts.get(0).getCommentCount()).as("评价数口径：只算 show_status=1 且归属本品牌商品")
                .isEqualTo(scalar("SELECT COUNT(*) FROM pms_comment c WHERE c.show_status = 1 AND EXISTS ("
                        + "SELECT 1 FROM pms_product p WHERE p.id = c.product_id AND p.brand_id = " + brandId + ")"));
        // 正向对照：我铺的那条可见行必须被算进去（隐藏那条不算）
        assertThat(counts.get(0).getCommentCount())
                .as("夹具的可见行必须在计数里（否则上面那条等式可以是两个 0）")
                .isGreaterThanOrEqualTo(1L);

        // ---- 按品牌筛评价：返回行的商品归属必须都是这个品牌，且隐藏那条不出现 ----
        com.dev.mall.common.api.CommonPage<com.dev.mall.dto.PmsCommentWithAi> mine =
                commentService.list(null, 1, brandId, 100, 1);
        assertThat(mine.getList()).as("本品牌列表里必须有我那条可见评价")
                .anySatisfy(row -> assertThat(row.getId()).isEqualTo(BRAND_COMMENT_SHOWN));
        assertThat(mine.getList()).as("隐藏行不许混进来").noneSatisfy(row -> assertThat(row.getId())
                .isEqualTo(BRAND_COMMENT_HIDDEN));
        assertThat(mine.getList()).as("别品牌的那条评价不在本品牌结果里").noneSatisfy(row -> assertThat(row.getId())
                .isEqualTo(BRAND_COMMENT_OTHER_BRAND));
        for (com.dev.mall.dto.PmsCommentWithAi row : mine.getList()) {
            assertThat(scalar("SELECT brand_id FROM pms_product WHERE id = " + row.getProductId()))
                    .as("返回的每一行都要真属于这个品牌（EXISTS 没写错位的证明）").isEqualTo(brandId);
        }

        // ---- 反向对照：换另一个 brandId，那条就必须出现（否则"不在结果里"可以是任何条件的功劳）----
        com.dev.mall.common.api.CommonPage<com.dev.mall.dto.PmsCommentWithAi> other =
                commentService.list(null, 1, otherBrandId, 100, 1);
        assertThat(other.getList()).as("正向对照：只换 brandId 就该看到别品牌那条")
                .anySatisfy(row -> assertThat(row.getId()).isEqualTo(BRAND_COMMENT_OTHER_BRAND));

        // ---- 回归对照：brandId 为 null 时不带品牌条件，总数须与全量一致 ----
        long unfiltered = commentService.list(null, 1, null, 100, 1).getTotal();
        assertThat(unfiltered).as("brandId=null 时不得改变总数（那条 <if> 整段不进 SQL）")
                .isEqualTo(scalar("SELECT COUNT(*) FROM pms_comment WHERE show_status = 1"));
        } finally {
            update("UPDATE pms_product SET delete_status = 0 WHERE id = " + softDeleteTarget);
            assertThat(scalar("SELECT delete_status FROM pms_product WHERE id = " + softDeleteTarget))
                    .as("软删标记必须还原（还原失败会污染同库里的其它用例）").isZero();
        }
    }

    /** 裸 JDBC 读一个标量（与 {@code update} 连同一台库，和被测代码互相独立）。 */
    private long scalar(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).as("标量查询必须有结果行：%s", sql).isTrue();
            return rs.getLong(1);
        }
    }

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

    /** 裸 JDBC 直读那几个 ai 列 —— 与被测的 MyBatis 映射互相独立（否则"映射坏了"与"夹具坏了"会互相顶罪）。 */
    private Object[] readAiColumns(long commentId) throws Exception {
        try (Connection c = AdminItMiddleware.connect();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT ai_sentiment, ai_aspects, ai_keywords, ai_suspicion FROM pms_comment WHERE id = ?")) {
            ps.setLong(1, commentId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return new Object[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)};
            }
        }
    }

    private void removeFixtures() throws Exception {
        update("DELETE FROM pms_comment WHERE id IN (" + COMMENT_OK + "," + COMMENT_BROKEN + ","
                + COMMENT_PLAIN + "," + BRAND_COMMENT_SHOWN + "," + BRAND_COMMENT_HIDDEN + ","
                + BRAND_COMMENT_OTHER_BRAND + ")");
    }

    private int countFixtures() throws Exception {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM pms_comment WHERE id IN ("
                     + COMMENT_OK + "," + COMMENT_BROKEN + "," + COMMENT_PLAIN + "," + BRAND_COMMENT_SHOWN + ","
                     + BRAND_COMMENT_HIDDEN + "," + BRAND_COMMENT_OTHER_BRAND + ")")) {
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
