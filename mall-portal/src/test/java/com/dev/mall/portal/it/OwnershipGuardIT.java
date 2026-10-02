package com.dev.mall.portal.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M-REG：把 BUG-B1（越权与资损）那五条只有 curl 黑盒读数的归属判据固化进回归网。
 * 判据原文与预期形态见 {@code docs/testing.md} §6 表；改前形态是「A 拿自己的 token 就能读/取消/投递 B 的单，
 * 以及用 B 的购物车行 id 把 B 的行置为已删除」，四条守卫分别是
 * {@code OmsPortalOrderServiceImpl.checkOrderOwner}（{@code :261-270}，被 {@code detail}/两个 cancel 复用）与
 * {@code OmsCartItemServiceImpl.updateAttr} 的 {@code andMemberIdEqualTo}（{@code :124-131}）。
 *
 * 🔴 三条纪律（都是本仓实测换来的）：
 * <ul>
 *   <li>会员态只能由真 HTTP 分发建立 —— 每个反证都先用 {@code /sso/login} 拿真 token，
 *       同形状正向对照（本人可读/可取消/可投递）紧跟在后面，否则「被拒」可能只是链路坏了（§5 更正段）。</li>
 *   <li>夹具一律 997_0xx 段并在 {@code @AfterEach} 连 {@code oms_order}/{@code oms_cart_item} 一起删干净：
 *       {@code PaymentCallbackIT}/{@code SeckillGuardIT} 的号段守卫（{@code id >= 980000} 必须为 0）是顺序依赖的。</li>
 *   <li>不建真订单（只插两行夹具订单）⇒ {@code oms_order} 的 AUTO_INCREMENT 不被本类比 HTTP 建单的类顶高。</li>
 * </ul>
 * 队列深度走 {@code AmqpAdmin.getQueueProperties}（{@code queue.op} 只读查询）而不是自己开原生连接：
 * 监听容器按 {@code auto-startup=false} 关着，队列本身仍由 {@code RabbitMqConfig} 在这条连接上声明出来。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-trans-placeholder-not-a-secret",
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
class OwnershipGuardIT {

    private static final long MEMBER_A = 997_301L;
    private static final long MEMBER_B = 997_302L;
    private static final long ORDER_OF_A = 997_101L;
    private static final long ORDER_OF_B = 997_102L;
    private static final long CART_OF_A = 997_201L;
    /** 🔴 批31 的 P-29 之后，光插 oms_cart_item 已经不够：那条 updateAttr 会走 add，而 add 要
     *  {@code pms_product} 与 {@code pms_sku_stock} 两行真在；批33 的 P-25 再要求规格带价。
     *  ⇒ 旧夹具一直在"写口不核存在性"这个前提下才是绿的，那条判据属于恒真的假绿。 */
    private static final long PRODUCT_FIXTURE = 997_001L;
    private static final String SKU_PRICE_FIXTURE = "198.00";
    private static final long CART_OF_B = 997_202L;
    private static final long ORDER_THAT_DOES_NOT_EXIST = 997_999L;
    private static final String TTL_QUEUE = "mall.order.cancel.ttl";

    /** 口令只活在本进程的夹具行里，不是任何环境的凭据 */
    private static final String MEMBER_PASSWORD = "it-owner-" + Long.toHexString(System.nanoTime());
    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private RabbitAdmin rabbitAdmin;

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
    void fixtures() {
        removeFixtures();
        MallMysqlContainer.update(
                memberSql(MEMBER_A, "it_owner_a", "IT owner A", "19900099701"),
                memberSql(MEMBER_B, "it_owner_b", "IT owner B", "19900099702"),
                orderSql(ORDER_OF_A, MEMBER_A),
                orderSql(ORDER_OF_B, MEMBER_B),
                productSql(),
                skuSql(CART_OF_A),
                skuSql(CART_OF_B),
                cartSql(CART_OF_A, MEMBER_A),
                cartSql(CART_OF_B, MEMBER_B));
    }

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM oms_order_item WHERE order_id IN (" + ORDER_OF_A + "," + ORDER_OF_B + ")",
                "DELETE FROM oms_order WHERE id IN (" + ORDER_OF_A + "," + ORDER_OF_B + ")"
                        + " OR member_id IN (" + MEMBER_A + "," + MEMBER_B + ")",
                "DELETE FROM oms_cart_item WHERE id IN (" + CART_OF_A + "," + CART_OF_B + ")"
                        + " OR member_id IN (" + MEMBER_A + "," + MEMBER_B + ")",
                "DELETE FROM pms_sku_stock WHERE product_id = " + PRODUCT_FIXTURE,
                "DELETE FROM pms_product WHERE id = " + PRODUCT_FIXTURE,
                "DELETE FROM ums_member WHERE id IN (" + MEMBER_A + "," + MEMBER_B + ")");
    }

    private static String memberSql(long id, String username, String nickname, String phone) {
        return "INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time)"
                + " VALUES (" + id + ", '" + username + "', '"
                + cn.hutool.crypto.digest.BCrypt.hashpw(MEMBER_PASSWORD, cn.hutool.crypto.digest.BCrypt.gensalt())
                + "', '" + nickname + "', '" + phone + "', 1, NOW())";
    }

    private static String orderSql(long id, long memberId) {
        return "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status,"
                + " receiver_name, receiver_phone)"
                + " VALUES (" + id + ", " + memberId + ", 'IT-OWN-" + id + "', NOW(), 0, 0, 0,"
                + " 1, 198.00, 198.00, 0, 0, 'IT name', '19900099700')";
    }

    /** 现读建表段：pms_product 只有 id/name 是 NOT NULL、pms_sku_stock 只有 id/sku_code 是 ⇒ 夹具不造多余形状 */
    private static String productSql() {
        return "INSERT INTO pms_product (id, name, product_sn, sub_title, pic, price, product_category_id,"
                + " brand_name, delete_status, publish_status)"
                + " VALUES (" + PRODUCT_FIXTURE + ", 'IT-owner-product', 'IT-SN-1', 'it fixture sub',"
                + " 'http://localhost:9000/mall/it-product.jpg', " + SKU_PRICE_FIXTURE + ", 19, 'IT 品牌', 0, 1)";
    }

    /** 规格 id 直接复用购物车行 id（旧夹具里的 product_sku_id 就是它）⇒ 两条车行各有自己的规格 */
    private static String skuSql(long id) {
        return "INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock, pic)"
                + " VALUES (" + id + ", " + PRODUCT_FIXTURE + ", 'IT-SKU-" + id + "', " + SKU_PRICE_FIXTURE
                + ", 50, 0, 'http://localhost:9000/mall/it-sku.jpg')";
    }

    private static String cartSql(long id, long memberId) {
        return "INSERT INTO oms_cart_item (id, member_id, product_id, product_sku_id, quantity, price,"
                + " product_name, product_sub_title, delete_status, create_date)"
                + " VALUES (" + id + ", " + memberId + ", " + PRODUCT_FIXTURE + ", " + id + ", 1, 198.00,"
                + " 'IT-owner-probe', 'it fixture', 0, NOW())";
    }

    private String tokenOf(String username) throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", username).param("password", MEMBER_PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        if (!m.find()) {
            throw new AssertionError("登录没拿到 token，响应=" + body);
        }
        return m.group(1);
    }

    /** §6 行 1：A 打 B 的订单详情必须是本仓失败体，且正向对照（本人读自己的单）同上下文可用 */
    @Test
    @DisplayName("订单详情：越权读到的是 code:500「订单不属于当前会员」，本人仍读得到")
    void orderDetailRejectsForeignMemberButAllowsOwner() throws Exception {
        String tokenA = tokenOf("it_owner_a");
        String tokenB = tokenOf("it_owner_b");

        mockMvc.perform(get("/order/detail/" + ORDER_OF_B).header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("订单不属于当前会员")));

        mockMvc.perform(get("/order/detail/" + ORDER_OF_B).header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("IT-OWN-" + ORDER_OF_B)));
    }

    /** §6 行 2：不存在的 id 必须是失败，不能再是「字段全 null 的空明细 + code:200」 */
    @Test
    @DisplayName("订单详情：不存在的 id 是 code:500「订单不存在」而不是空明细 200")
    void missingOrderFailsInsteadOfReturningEmptyDetail() throws Exception {
        String tokenA = tokenOf("it_owner_a");

        mockMvc.perform(get("/order/detail/" + ORDER_THAT_DOES_NOT_EXIST).header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("订单不存在")));

        mockMvc.perform(get("/order/detail/" + ORDER_OF_A).header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    /** §6 行 3：A 取消 B 的单被拒且 B 的 status 一动不动；B 自己取消则 0→4 */
    @Test
    @DisplayName("用户取消订单：越权被拒且他人订单 status 不变，本人取消生效")
    void cancelUserOrderCannotTouchForeignOrder() throws Exception {
        String tokenA = tokenOf("it_owner_a");
        String tokenB = tokenOf("it_owner_b");

        mockMvc.perform(post("/order/cancelUserOrder").param("orderId", String.valueOf(ORDER_OF_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500));
        assertThat(orderStatus(ORDER_OF_B)).isEqualTo(0L);

        mockMvc.perform(post("/order/cancelUserOrder").param("orderId", String.valueOf(ORDER_OF_B))
                        .header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
        assertThat(orderStatus(ORDER_OF_B)).isEqualTo(4L);
    }

    /** §6 行 4：A 把 B 的待付单投进延时取消队列必须被拒，且队列里真的不多那条消息 */
    @Test
    @DisplayName("延时取消投递：越权被拒且延迟队列消息数不变，本人投递消息数 +1")
    void delayCancelMessageIsNotPublishedForForeignOrder() throws Exception {
        String tokenA = tokenOf("it_owner_a");
        String tokenB = tokenOf("it_owner_b");
        long before = ttlQueueDepth();

        mockMvc.perform(post("/order/cancelOrder").param("orderId", String.valueOf(ORDER_OF_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500));
        // 🔴 批126：反证侧先给「万一真被发出的消息」留一点可见时间再断深度不变 —— 原写法紧贴请求即读，
        //    若入队可见时延恰好在毫秒级，非法消息会在这一侧假绿（同源问题的另一面）。
        Thread.sleep(300);
        assertThat(ttlQueueDepth()).as("越权请求不得产生延时消息").isEqualTo(before);

        mockMvc.perform(post("/order/cancelOrder").param("orderId", String.valueOf(ORDER_OF_A))
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
        // 🔴 批126 实测：投递成功只代表「帧已写出」，broker 入队与下一次 depth 读数之间存在实现时延
        //    （本批 3 跑 2 红，红点均为此条：发布日志在、紧贴读数仍少 1）⇒ 正向断言改为有界轮询。
        //    等不到 before+1 才红 —— 消息真丢了/真发重了都仍然红，不再把毫秒级可见时延误报成缺投递。
        long depth = awaitTtlQueueDepth(before + 1);
        assertThat(depth).as("正向对照：本人投递必须真的进队列").isEqualTo(before + 1);
    }

    /** §6 行 5：A 用 B 的购物车行 id 改规格必须是 code:500，且 B 的行 delete_status 仍为 0 */
    @Test
    @DisplayName("购物车改规格：借他人 cartItemId 改不动别人那行，本人改规格生效")
    void cartUpdateAttrDoesNotDeleteForeignCartItem() throws Exception {
        String tokenA = tokenOf("it_owner_a");
        String tokenB = tokenOf("it_owner_b");

        mockMvc.perform(post("/cart/update/attr").header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":" + CART_OF_B + ",\"productId\":" + PRODUCT_FIXTURE + ",\"productSkuId\":" + CART_OF_B
                                + ",\"quantity\":1,\"price\":198.00,\"productAttr\":\"IT-attr-foreign\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500));
        assertThat(cartDeleteStatus(CART_OF_B)).as("B 的那行不能被别人的请求置为已删除").isEqualTo(0L);

        mockMvc.perform(post("/cart/update/attr").header("Authorization", "Bearer " + tokenB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":" + CART_OF_B + ",\"productId\":" + PRODUCT_FIXTURE + ",\"productSkuId\":" + CART_OF_B
                                + ",\"quantity\":1,\"price\":0.01,\"productAttr\":\"IT-attr-owner\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
        assertThat(cartDeleteStatus(CART_OF_B)).as("正向对照：本人改规格会把原行置为已删除再新增").isEqualTo(1L);
        // 🔴 P-25：同一次请求里客户端故意把 price 压成 0.01，而 add 的写侧回填必须让它落规格价 ——
        //    这一条在旧夹具（两端都写 198.00）下是恒真的，所以 payload 里那个 0.01 才是这条判据的牙。
        assertThat(cartPriceOfNewRow(MEMBER_B, CART_OF_B))
                .as("换规格那条新行的价格必须来自 pms_sku_stock，不是请求体里那个 0.01")
                .isEqualByComparingTo(SKU_PRICE_FIXTURE);
    }

    private long orderStatus(long orderId) {
        return MallMysqlContainer.scalarLong("SELECT status FROM oms_order WHERE id = " + orderId);
    }

    /** 新行的主键是自动增的，按"会员 + 规格 + 活行"取价比按 id 猜稳 */
    private java.math.BigDecimal cartPriceOfNewRow(long memberId, long skuId) {
        String raw = MallMysqlContainer.scalarString("SELECT price FROM oms_cart_item"
                + " WHERE member_id = " + memberId + " AND product_sku_id = " + skuId
                + " AND delete_status = 0");
        return raw == null ? null : new java.math.BigDecimal(raw);
    }

    private long cartDeleteStatus(long cartItemId) {
        return MallMysqlContainer.scalarLong("SELECT delete_status FROM oms_cart_item WHERE id = " + cartItemId);
    }

    /**
     * 批126：有界轮询等队列深度到期望值（最多 5 s、步长 100 ms），返回最后一次读数由调用方断言。
     * 适用于「发布刚发生」的正向断言；反证侧不用它（反证要的是"没变"，等待不改变结论、只降低假绿）。
     */
    private long awaitTtlQueueDepth(long expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        long depth = ttlQueueDepth();
        while (depth != expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
            depth = ttlQueueDepth();
        }
        return depth;
    }

    /** {@code queue.op} 查询只读队列深度；首次调用会经 Spring 的连接把 {@code RabbitMqConfig} 声明的队列建出来 */
    private long ttlQueueDepth() {
        QueueInformation info = rabbitAdmin.getQueueInfo(TTL_QUEUE);
        assertThat(info).as("延迟取消队列必须先被声明出来，否则这条判据无从计数").isNotNull();
        return info.getMessageCount();
    }
}
