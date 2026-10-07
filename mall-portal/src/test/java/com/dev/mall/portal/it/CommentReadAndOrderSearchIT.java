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
import org.springframework.test.web.servlet.MvcResult;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 批239 · P-42 的三把读口（用户 10-08「按你的推荐做」批准的纯新增面）：
 * <ul>
 *   <li>G-2 待评价列表 {@code GET /comment/pending} 与我的评价 {@code GET /comment/my}；</li>
 *   <li>G-12 {@code POST /cart/add} 现在回 {@code data.cartId}；</li>
 *   <li>G-18 {@code GET /order/list} 多一个 {@code keyword}（按订单号筛，含通配符转义）。</li>
 * </ul>
 *
 * <p>🔴 三条设计前提都在这份文件里被现证，不是注释里说说：
 * ① <b>判据同源</b>——"待评价列表说能评"的那一行，提交口必定放行（测试里真的提交一次并看它从列表消失）；
 * ② <b>会员隔离</b>——B 无论用哪个口都看不见 A 的行，keyword 也不能穿透归属；
 * ③ <b>向后兼容</b>——不传 keyword 与改前逐字同结果；{@code %} 当字面量处理（未转义就会把全部单搜出来，那正是变异要抓的形状）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b239-placeholder-not-a-secret",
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
class CommentReadAndOrderSearchIT {

    private static final long MEMBER_A = 997_601L;
    private static final long MEMBER_B = 997_602L;
    private static final String USER_A = "it_b239_a";
    private static final String USER_B = "it_b239_b";
    private static final String PWD_A = "it-b239a-" + Long.toHexString(System.nanoTime());
    private static final String PWD_B = "it-b239b-" + Long.toHexString(System.nanoTime());
    private static final long ORDER_A_SHIPPED = 998_601L;   // status=2 已发货 ⇒ 可评价
    private static final long ORDER_A_UNPAID = 998_602L;    // status=0 待付款 ⇒ 不可评价
    private static final long ORDER_B_SHIPPED = 998_611L;
    private static final long ITEM_A_1 = 999_601L;          // 已评价（且那条评价 show_status=0）
    private static final long ITEM_A_2 = 999_602L;          // 未评价 ⇒ 应出现在待评价
    private static final long ITEM_A_3 = 999_603L;          // 在未付款单里 ⇒ 不该出现
    private static final long ITEM_B_1 = 999_611L;
    private static final String SN_A_SHIPPED = "ITB239AShipped0001";
    private static final String SN_A_UNPAID = "ITB239AUnpaid00002";
    private static final String SN_B_SHIPPED = "ITB239BShipped0003";
    private static final String TEST_ONLY_JWT_SECRET = "it-b239-" + UUID.randomUUID();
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
                member(MEMBER_A, USER_A, "19900097601", PWD_A),
                member(MEMBER_B, USER_B, "19900097602", PWD_B),
                order(ORDER_A_SHIPPED, MEMBER_A, SN_A_SHIPPED, 2),
                order(ORDER_A_UNPAID, MEMBER_A, SN_A_UNPAID, 0),
                order(ORDER_B_SHIPPED, MEMBER_B, SN_B_SHIPPED, 2),
                item(ITEM_A_1, ORDER_A_SHIPPED, SN_A_SHIPPED, 26, "IT239 商品一"),
                item(ITEM_A_2, ORDER_A_SHIPPED, SN_A_SHIPPED, 27, "IT239 商品二"),
                item(ITEM_A_3, ORDER_A_UNPAID, SN_A_UNPAID, 28, "IT239 商品三"),
                item(ITEM_B_1, ORDER_B_SHIPPED, SN_B_SHIPPED, 26, "IT239 商品一"),
                // A 已评过 ITEM_A_1，而且那条**未过审**（show_status=0）：
                // ⇒ 它既不该出现在待评价，又**应该**出现在"我的评价"（审核中也要让买家看见）
                "INSERT INTO pms_comment (id, product_id, member_id, order_item_id, member_nick_name, product_name,"
                        + " star, content, show_status, create_time, collect_couont, read_count, replay_count)"
                        + " VALUES (996601, 26, " + MEMBER_A + ", " + ITEM_A_1 + ", '" + USER_A + "', 'IT239 商品一',"
                        + " 5, '待审核的那条评价', 0, NOW(), 0, 0, 0)");
    }

    @AfterEach
    void clean() {
        MallMysqlContainer.update(
                "DELETE FROM pms_comment WHERE id = 996601 OR member_id IN (" + MEMBER_A + "," + MEMBER_B + ")",
                "DELETE FROM oms_order_item WHERE id IN (" + ITEM_A_1 + "," + ITEM_A_2 + "," + ITEM_A_3 + "," + ITEM_B_1 + ")",
                "DELETE FROM oms_order WHERE id IN (" + ORDER_A_SHIPPED + "," + ORDER_A_UNPAID + "," + ORDER_B_SHIPPED + ")",
                "DELETE FROM oms_cart_item WHERE member_id IN (" + MEMBER_A + "," + MEMBER_B + ")",
                "DELETE FROM ums_member WHERE id IN (" + MEMBER_A + "," + MEMBER_B + ")");
    }

    private static String member(long id, String user, String phone, String pwd) {
        // 列名以夹具容器里的实际 schema 为准（第一枪现证：这里没有 source 列，写上去就是 6 发全红）
        return "INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time, integration, growth) "
                + " VALUES (" + id + ", '" + user + "', '" + BCrypt.hashpw(pwd, BCrypt.gensalt()) + "', '" + user + "', '"
                + phone + "', 1, NOW(), 100, 200)";
    }

    private static String order(long id, long memberId, String sn, int status) {
        return "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, delete_status, order_type, source_type, "
                + "total_amount, pay_amount, freight_amount, promotion_amount, integration_amount, coupon_amount, discount_amount, "
                + "receiver_name, receiver_phone, receiver_post_code, receiver_province, receiver_city, receiver_region, receiver_detail_address) "
                + "VALUES (" + id + ", " + memberId + ", '" + sn + "', NOW(), " + status + ", 0, 0, 1, 100, 100, 0, 0, 0, 0, 0, "
                + "'IT239 收件人', '19900000000', '000000', '省', '市', '区', '测试地址')";
    }

    private static String item(long id, long orderId, String sn, long productId, String name) {
        // 列名以现库为准（information_schema 现证）：oms_order_item 没有 product_real_price 这一列，别凭印象写
        return "INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_pic, product_price, "
                + "product_quantity, product_sku_id, product_sku_code, product_attr, real_amount) "
                + "VALUES (" + id + ", " + orderId + ", '" + sn + "', " + productId + ", '" + name + "', 'http://localhost:9000/mall/x.jpg', "
                + "50, 1, 0, 'IT239-SKU-" + id + "', '规格:默认', 50)";
    }

    private String login(String user, String pwd) throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", user).param("password", pwd))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return m.group(1);
    }

    private JsonNode getJson(String path, String token) throws Exception {
        MvcResult r = mockMvc.perform(get(path).header("Authorization", "Bearer " + token)).andReturn();
        return JSON.readTree(r.getResponse().getContentAsString());
    }

    private static String idsOf(JsonNode list) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode n : list) {
            sb.append(n.path("orderItemId").asText()).append(',');
        }
        return sb.toString();
    }

    @Test
    @DisplayName("G-2 待评价：只回「已支付未取消 + 还没评过」的行，且别人的行一条都不许出现")
    void pendingListShapeAndIsolation() throws Exception {
        String tokA = login(USER_A, PWD_A);
        JsonNode data = getJson("/comment/pending?pageSize=20&pageNum=1", tokA).path("data");
        assertThat(data.path("list").size()).as("A 应只有 ITEM_A_2 可评价（已评的/未付款单的都不算）").isEqualTo(1);
        assertThat(data.path("list").get(0).path("orderItemId").asLong()).isEqualTo(ITEM_A_2);
        assertThat(data.path("list").get(0).path("orderSn").asText()).isEqualTo(SN_A_SHIPPED);
        assertThat(data.path("list").get(0).path("productId").asLong()).isEqualTo(27L);
        assertThat(idsOf(data.path("list"))).doesNotContain(String.valueOf(ITEM_A_1)).doesNotContain(String.valueOf(ITEM_A_3))
                .as("待评价里不许有已评过的行、未付款单的行").doesNotContain(String.valueOf(ITEM_B_1));

        String tokB = login(USER_B, PWD_B);
        JsonNode bData = getJson("/comment/pending?pageSize=20&pageNum=1", tokB).path("data");
        assertThat(idsOf(bData.path("list"))).as("B 只看得见自己那一行").isEqualTo(ITEM_B_1 + ",");
        assertThat(idsOf(bData.path("list"))).doesNotContain(String.valueOf(ITEM_A_2));
    }

    @Test
    @DisplayName("G-2 判据同源：列表说能评的那一行，提交口真的放行，提交后它从列表消失")
    void pendingAndCreateShareOnePredicate() throws Exception {
        String tokA = login(USER_A, PWD_A);
        assertThat(idsOf(getJson("/comment/pending?pageSize=20", tokA).path("data").path("list")))
                .as("前置：ITEM_A_2 在待评价里").contains(ITEM_A_2 + ",");

        MvcResult res = mockMvc.perform(post("/comment/create")
                .header("Authorization", "Bearer " + tokA)
                .contentType("application/json")
                .content("{\"orderItemId\":" + ITEM_A_2 + ",\"star\":4,\"content\":\"同源判据这条\"}")).andReturn();
        JsonNode created = JSON.readTree(res.getResponse().getContentAsString());
        assertThat(created.path("code").asInt()).as("列表说有、提交却说不能评 = 两份判据漂移，改前正是这个形状").isEqualTo(200);

        assertThat(idsOf(getJson("/comment/pending?pageSize=20", tokA).path("data").path("list")))
                .as("提交成功后该消失").doesNotContain(ITEM_A_2 + ",");
    }

    @Test
    @DisplayName("G-2 我的评价：含未过审行且字段真的映射出来；商详那条仍只回过审（两口径刻意不同）")
    void myListIncludesUnapprovedWhilePublicListDoesNot() throws Exception {
        String tokA = login(USER_A, PWD_A);
        // 再加一条**已过审**的。🔴 order_item_id 必须换一个（pms_comment 上有 uk_order_item 唯一键，
        // 同一条订单项插第二条会直接 DuplicateKey —— 那也是"一人一单一条"的那道兜底）
        MallMysqlContainer.update("INSERT INTO pms_comment (id, product_id, member_id, order_item_id, member_nick_name,"
                + " product_name, star, content, show_status, create_time, collect_couont, read_count, replay_count)"
                + " VALUES (996602, 26, " + MEMBER_A + ", " + ITEM_A_2 + ", '" + USER_A + "', 'IT239 商品二',"
                + " 3, '已过审的那条评价', 1, NOW() + INTERVAL 1 SECOND, 0, 0, 0)");
        try {
            JsonNode data = getJson("/comment/my?pageSize=20&pageNum=1", tokA).path("data");
            assertThat(data.path("total").asLong()).as("两条都在（一条在审、一条已过审）").isEqualTo(2L);
            JsonNode newest = data.path("list").get(0);
            assertThat(newest.path("id").asLong()).as("按 create_time desc 排，最新是那条过审的").isEqualTo(996602L);
            // 🔴 下面两发是"字段真的映射出来了"的证据：不起 camelCase 别名时这里会拿到 0/缺节点（第一枪现证过）
            assertThat(newest.path("showStatus").asInt()).as("show_status=1 要如实映射（0 是缺字段的默认值，所以必须有 1 这一侧）")
                    .isEqualTo(1);
            assertThat(newest.path("star").asInt()).isEqualTo(3);
            assertThat(newest.path("orderItemId").asLong()).isEqualTo(ITEM_A_2);
            assertThat(newest.path("memberIp").isMissingNode() || newest.path("memberIp").isNull())
                    .as("🔴 我的评价也不回 member_ip —— 上面 star 有值 ⇒ 这条缺席是真缺席，不是整行都没映射").isTrue();
            assertThat(data.path("list").get(1).path("showStatus").asInt())
                    .as("在审的那条也要给出来（show_status=0 如实回）").isZero();

            // 对照：同一条商品的公开列表仍然只回过审的那条，未过审的一条都不许漏
            JsonNode pub = getJson("/comment/list/26?pageSize=20&pageNum=1", tokA).path("data");
            assertThat(idsOfPub(pub)).as("商详公开列表里有已过审的 996602").contains("996602");
            assertThat(idsOfPub(pub)).as("未过审的 996601 绝不能出现在商详公开列表").doesNotContain("996601");

            String tokB = login(USER_B, PWD_B);
            assertThat(getJson("/comment/my?pageSize=20", tokB).path("data").path("list").size())
                    .as("B 的「我的评价」里不许有 A 的行").isZero();
        } finally {
            MallMysqlContainer.update("DELETE FROM pms_comment WHERE id = 996602");
        }
    }

    private static String idsOfPub(JsonNode data) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode n : data.path("list")) {
            sb.append(n.path("id").asText()).append(',');
        }
        return sb.toString();
    }

    @Test
    @DisplayName("未登录：/comment/my 与 /comment/pending 都回 code:401，不是匿名可读、也不是 500")
    void bothReadApisNeedLogin() throws Exception {
        assertThat(getJson("/comment/my?pageSize=5", "").path("code").asInt()).isEqualTo(401);
        assertThat(getJson("/comment/pending?pageSize=5", "").path("code").asInt()).isEqualTo(401);
    }

    @Test
    @DisplayName("G-12 cart/add 回 cartId：新建与合并两次都指同一行，且 quantity 累加、count 键仍在")
    void cartAddReturnsCartId() throws Exception {
        String tokA = login(USER_A, PWD_A);
        long productId = 26L;
        long skuId = MallMysqlContainer.scalarLong("SELECT id FROM pms_sku_stock WHERE product_id = " + productId + " LIMIT 1");
        assertThat(skuId).as("夹具前置：商品 26 要有规格行").isPositive();
        String body = "{\"productId\":" + productId + ",\"productSkuId\":" + skuId + ",\"quantity\":1}";

        JsonNode first = JSON.readTree(mockMvc.perform(post("/cart/add").header("Authorization", "Bearer " + tokA)
                .contentType("application/json").content(body)).andReturn().getResponse().getContentAsString());
        assertThat(first.path("code").asInt()).isEqualTo(200);
        long cartId = first.path("data").path("cartId").asLong();
        assertThat(cartId).as("🔴 改前 data 就是一个数字，这里必须拿到行 id（G-12 的全部意义）").isPositive();
        assertThat(first.path("data").has("count")).as("旧键 count 必须还在（H5/PC 兼容前提）").isTrue();
        assertThat(first.path("data").path("quantity").asInt()).isEqualTo(1);

        // 与读侧一致：/cart/list 的 data 就是数组（CommonResult<List<OmsCartItem>>，无分页壳），
        // 里面必须能找到刚拿到的那一行 id
        JsonNode cartList = getJson("/cart/list", tokA).path("data");
        long matched = -1;
        for (JsonNode n : cartList) {
            if (n.path("id").asLong() == cartId) {
                matched = n.path("id").asLong();
            }
        }
        assertThat(matched).as("cartId 必须能在 /cart/list 里找到同一行").isEqualTo(cartId);

        JsonNode second = JSON.readTree(mockMvc.perform(post("/cart/add").header("Authorization", "Bearer " + tokA)
                .contentType("application/json").content(body)).andReturn().getResponse().getContentAsString());
        assertThat(second.path("data").path("cartId").asLong())
                .as("合并分支要回同一行 id（⛔ 不该新建第二行）").isEqualTo(cartId);
        assertThat(second.path("data").path("quantity").asInt()).as("同 sku 再加一件 ⇒ 数量累加").isEqualTo(2);
    }

    @Test
    @DisplayName("G-18 订单号搜索：不传=与改前逐字同结果；命中 1 行；通配符按字面量；别人的单号搜不到")
    void orderListKeywordNarrowingIsSafe() throws Exception {
        String tokA = login(USER_A, PWD_A);
        assertThat(listTotal("", tokA).path("total").asLong())
                .as("A 自己有两条单（夹具）；这一发同时是不传 keyword 的基线").isEqualTo(2L);

        JsonNode hit = listTotal(SN_A_SHIPPED, tokA);
        assertThat(hit.path("total").asLong()).isEqualTo(1L);
        assertThat(hit.path("list").get(0).path("orderSn").asText()).isEqualTo(SN_A_SHIPPED);

        assertThat(listTotal("IT239NOTEXIST", tokA).path("total").asLong())
                .as("不存在的单号 ⇒ 0 行（不是返回全部）").isZero();

        // 🔴 变异点（两发各钉一个通配符）：若不转义，这两条都会命中 1 行（% 当"任意串"、_ 当"任意单字符"）；
        //    转义后按字面量匹配 ⇒ 0 行。用 .param() 传值，避开 URL 编码层带来的"看起来绿其实没测到"。
        assertThat(listTotal("ITB239A%0001", tokA).path("total").asLong())
                .as("keyword 里的 % 必须是字面量（否则用户输一个 % 就等于取消筛选）").isZero();
        assertThat(listTotal("ITB239AShipped000_", tokA).path("total").asLong())
                .as("keyword 里的 _ 同理，不许当任意单字符用").isZero();

        String tokB = login(USER_B, PWD_B);
        assertThat(listTotal(SN_A_SHIPPED, tokB).path("total").asLong())
                .as("B 拿 A 的单号搜 ⇒ 0 行，keyword 不能穿透会员归属").isZero();
    }

    /** 用 .param() 传 keyword（⛔ 不拼进 URL）：省掉"URL 编码到底解没解"这一层不确定，判据才落在转义逻辑本身。 */
    private JsonNode listTotal(String keyword, String token) throws Exception {
        var builder = get("/order/list").param("status", "-1").param("pageSize", "20").param("pageNum", "1")
                .header("Authorization", "Bearer " + token);
        if (!keyword.isEmpty()) {
            builder = builder.param("keyword", keyword);
        }
        return JSON.readTree(mockMvc.perform(builder).andReturn().getResponse().getContentAsString()).path("data");
    }
}
