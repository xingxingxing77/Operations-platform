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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 批341 · 门户读侧四件的**行为面**（台账 `plan/09` §6：A 段 11/12/19 + E 段 pageNum）。
 *
 * <p>四格判据都对着**真 MySQL**（夹具容器）打真 HTTP 链路（MockMvc）：
 * <ul>
 *   <li>A11：未上架商品搜不到（{@code /product/search} 补了 {@code publish_status = 1} 之后才会如此）；</li>
 *   <li>A12：{@code keyword=%}/{@code _} 按字面量匹配，不再等于「取消筛选」；</li>
 *   <li>A19：{@code /cart/update/quantity?quantity=-5} 拒且库不动；</li>
 *   <li>④：省掉 pageNum 拿到首页，不是改前默认 0 的空页。</li>
 * </ul>
 *
 * <p>🔴 变异刀口（收紧说明写在每格注释）：本类四格分别由 M1（摘 publish 过滤）/ M2（摘转义）/
 * M3（摘数量守卫）/ M4（默认值回 0）打红 —— 单测版在 {@code PortalProductSearchFaceTest} 与
 * {@code CartUpdateQuantityGuardTest}。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b341-placeholder-not-a-secret",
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
class PortalSearchFaceIT {

    private static final long PROD_PUBLISHED = 997341L;
    private static final long PROD_UNPUBLISHED = 997342L;
    private static final long PROD_PERCENT = 997343L;
    private static final long PROD_UNDERSCORE = 997344L;
    private static final String NAME_PUBLISHED = "IT341 常规上架商品";
    private static final String NAME_UNPUBLISHED = "IT341 下架商品";
    private static final String NAME_PERCENT = "IT341 百分号%特价";
    private static final String NAME_UNDERSCORE = "IT341 下划线_特价";

    private static final long MEMBER_C = 997_603L;
    private static final String USER_C = "it_b341_c";
    private static final String PWD_C = "it-b341c-" + Long.toHexString(System.nanoTime());
    private static final String TEST_ONLY_JWT_SECRET = "it-b341-" + UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();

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
    void seed() {
        clean();
        MallMysqlContainer.update(
                product(PROD_PUBLISHED, NAME_PUBLISHED, 1),
                product(PROD_UNPUBLISHED, NAME_UNPUBLISHED, 0),
                product(PROD_PERCENT, NAME_PERCENT, 1),
                product(PROD_UNDERSCORE, NAME_UNDERSCORE, 1),
                member(MEMBER_C, USER_C, "19900097611", PWD_C));
    }

    @AfterEach
    void clean() {
        MallMysqlContainer.update(
                "DELETE FROM pms_product WHERE id IN (" + PROD_PUBLISHED + "," + PROD_UNPUBLISHED + ","
                        + PROD_PERCENT + "," + PROD_UNDERSCORE + ")",
                "DELETE FROM oms_cart_item WHERE member_id = " + MEMBER_C,
                "DELETE FROM ums_member WHERE id = " + MEMBER_C);
    }

    private static String product(long id, String name, int publishStatus) {
        return "INSERT INTO pms_product (id, product_sn, name, price, publish_status, delete_status, sale, stock, sort)"
                + " VALUES (" + id + ", 'IT341-" + id + "', '" + name + "', 199.00, " + publishStatus + ", 0, 0, 100, 0)";
    }

    private static String member(long id, String user, String phone, String pwd) {
        return "INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time, integration, growth) "
                + " VALUES (" + id + ", '" + user + "', '" + BCrypt.hashpw(pwd, BCrypt.gensalt()) + "', '" + user + "', '"
                + phone + "', 1, NOW(), 100, 200)";
    }

    /** 用 .param() 传关键词（⛔ 不拼进 URL）：判据落在转义/过滤逻辑本身，不落在 URL 编码层 */
    private JsonNode search(String keyword, int pageSize) throws Exception {
        var builder = get("/product/search").param("pageSize", String.valueOf(pageSize));
        if (keyword != null) {
            builder = builder.param("keyword", keyword);
        }
        return JSON.readTree(mockMvc.perform(builder).andReturn().getResponse().getContentAsString());
    }

    private static List<String> namesOf(JsonNode root) {
        List<String> names = new ArrayList<>();
        for (JsonNode node : root.path("data").path("list")) {
            names.add(node.path("name").asText());
        }
        return names;
    }

    @Test
    @DisplayName("A11：未上架商品搜不到（下架件连价一起藏）；同批上架件照常命中（阳性对照）")
    void unpublishedProductIsInvisible() throws Exception {
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM pms_product WHERE id = " + PROD_UNPUBLISHED
                        + " AND delete_status = 0 AND publish_status = 0"))
                .as("前置：那条下架件真的在库、真的未上架（不是夹具写歪了）").isEqualTo(1L);

        JsonNode root = search("IT341", 100);
        assertThat(root.path("code").asInt()).isEqualTo(200);
        assertThat(root.path("data").path("total").asLong())
                .as("四条夹具里三条上架、一条下架；下架那条不许算进 total（变异 M1 摘 publish 过滤 ⇒ 4）")
                .isEqualTo(3L);
        assertThat(namesOf(root))
                .contains(NAME_PUBLISHED, NAME_PERCENT, NAME_UNDERSCORE)
                .doesNotContain(NAME_UNPUBLISHED);
    }

    @Test
    @DisplayName("A12：keyword=% 只命中名字里真的有 % 的那条（未转义时整张上架表都会命中）")
    void percentKeywordMatchesLiteralOnly() throws Exception {
        JsonNode root = search("%", 100);
        assertThat(root.path("data").path("total").asLong())
                .as("全库名字含字面量 % 的上架商品只有夹具那一条（变异 M2 摘转义 ⇒ 全部上架品都命中）")
                .isEqualTo(1L);
        assertThat(namesOf(root)).containsExactly(NAME_PERCENT);
    }

    @Test
    @DisplayName("A12：keyword=_ 同理（下划线是字面量，不是任意单字符）")
    void underscoreKeywordMatchesLiteralOnly() throws Exception {
        JsonNode root = search("_", 100);
        assertThat(root.path("data").path("total").asLong())
                .as("名字含字面量 _ 的上架商品只有夹具那一条（未转义 ⇒ 每个有名字的商品都命中）")
                .isEqualTo(1L);
        assertThat(namesOf(root)).containsExactly(NAME_UNDERSCORE);
    }

    @Test
    @DisplayName("④ pageNum 基线：省掉 pageNum 时拿到首页（恰一页满条），不是改前默认 0 的空页")
    void omittingPageNumYieldsFirstPage() throws Exception {
        JsonNode root = search("IT341", 2);
        // 🔴 只钉「恰好一页满条」这一个形状，⛔ 不断 total（否则 M1 摘 publish 过滤会连坐本格）：
        //    0 条 = 默认值回 0 后的旧空页形状；3/4 条 = 分页整体失效。两病都能打红，正常态恰为 2。
        assertThat(root.path("data").path("list").size())
                .as("pageSize=2 的首页应恰好 2 条（变异 M4 默认值回 0 ⇒ 空页）")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("A19 HTTP 面：quantity=-5 拒且库不动；quantity=3 写入生效（阳性对照）")
    void cartQuantityGuardOverHttp() throws Exception {
        String token = login(USER_C, PWD_C);
        long skuId = MallMysqlContainer.scalarLong("SELECT id FROM pms_sku_stock WHERE product_id = 26 LIMIT 1");
        assertThat(skuId).as("夹具前置：商品 26 要有规格行").isPositive();

        JsonNode added = JSON.readTree(mockMvc.perform(post("/cart/add")
                .header("Authorization", "Bearer " + token)
                .contentType("application/json")
                .content("{\"productId\":26,\"productSkuId\":" + skuId + ",\"quantity\":1}"))
                .andReturn().getResponse().getContentAsString());
        long cartId = added.path("data").path("cartId").asLong();
        assertThat(cartId).as("前置：加购拿到行 id（" + added + "）").isPositive();

        JsonNode rejected = JSON.readTree(mockMvc.perform(get("/cart/update/quantity")
                .param("id", String.valueOf(cartId)).param("quantity", "-5")
                .header("Authorization", "Bearer " + token)).andReturn().getResponse().getContentAsString());
        assertThat(rejected.path("code").asInt())
                .as("改前这一发是 code:200 + 库里出现 -5（变异 M3 摘守卫）").isEqualTo(500);
        assertThat(rejected.path("message").asText()).contains("购买数量必须大于 0");
        assertThat(MallMysqlContainer.scalarLong("SELECT quantity FROM oms_cart_item WHERE id = " + cartId))
                .as("库里那一行不许变成 -5").isEqualTo(1L);

        JsonNode accepted = JSON.readTree(mockMvc.perform(get("/cart/update/quantity")
                .param("id", String.valueOf(cartId)).param("quantity", "3")
                .header("Authorization", "Bearer " + token)).andReturn().getResponse().getContentAsString());
        assertThat(accepted.path("code").asInt())
                .as("阳性对照：合法数量照常写（守卫只挡 ≤0，不是把整条口打死）").isEqualTo(200);
        assertThat(MallMysqlContainer.scalarLong("SELECT quantity FROM oms_cart_item WHERE id = " + cartId)).isEqualTo(3L);
    }

    private String login(String user, String pwd) throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", user).param("password", pwd))
                .andReturn().getResponse().getContentAsString();
        Matcher matcher = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(matcher.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return matcher.group(1);
    }
}
