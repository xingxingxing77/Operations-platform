package com.dev.mall.portal.it;

import cn.hutool.crypto.digest.BCrypt;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 批154 · **折扣券的钱路**活体判据（真 MySQL + 真 Redis + 真下单；纸面
 * {@code docs/backend/ai-marketing-discount-change-order.md} §4 第 3 项 / §8.2）。
 *
 * <p>两半靠 {@code @Order} 定序：
 * <ol>
 *   <li><b>未迁移库</b>（本仓 {@code document/sql/mall.sql} 的形态，这一列还不存在）：满减券的下单金额
 *       **逐字不变**，且券列表响应里**不出现** {@code discount} 字段 ⇒ 证明读侧的守卫"列不在就一次都不引用它"。</li>
 *   <li><b>迁移后</b>（测试容器里 {@code ALTER TABLE … ADD COLUMN discount}）：折扣券按
 *       {@code 总价 × (1 − discount/10)} 抵扣、分摊到订单项之和 == 券优惠总额、实付 == 总价 − 券额；
 *       **同库同链路的满减券照旧**（= 阳性对照）。收尾 {@code DROP COLUMN} 还原形态。</li>
 * </ol>
 *
 * <p>夹具纪律照 {@code OrderCalcAndIdempotencyIT}：商品 36 / sku 163（{@code promotion_type=0}，
 * ⛔ 不碰 {@code pms_sku_stock} 98/102 两条一手证据行）；券 id 用 997_95x 段、按段删。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b154-placeholder-not-a-secret",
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
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OrderDiscountCouponIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b154-" + UUID.randomUUID();
    private static final long MEMBER_ID = 997_802L;
    private static final String USERNAME = "it_b154_user";
    private static final String PASSWORD = "it-b154-" + Long.toHexString(System.nanoTime());
    private static final long ADDRESS_ID = 997_802L;
    private static final long SKU_ID = 163L;
    private static final long COUPON_FROM = 997_951L;
    private static final long COUPON_TO = 997_959L;
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private long cartSeq = 997_810L;
    private int couponSeq = 0;
    private final Set<Long> cartIds = new LinkedHashSet<>();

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
    void fixtures() {
        removeAll();
        MallMysqlContainer.update(
                "INSERT INTO ums_member (id, username, password, nickname, phone, status, member_level_id, growth, integration, create_time)"
                        + " VALUES (" + MEMBER_ID + ", '" + USERNAME + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                        + "', '" + USERNAME + "', '199000997802', 1, 1, 0, 0, NOW())",
                "INSERT INTO ums_member_receive_address (id, member_id, name, phone_number, default_status, province,"
                        + " city, region, detail_address, post_code)"
                        + " VALUES (" + ADDRESS_ID + ", " + MEMBER_ID + ", 'IT 收件人', '199000997802', 1,"
                        + " '北京', '北京市', '朝阳区', 'IT 路 1 号', '100000')");
        couponSeq = 0;
    }

    @AfterEach
    void cleanUp() {
        removeAll();
    }

    private void removeAll() {
        MallMysqlContainer.update(
                "DELETE FROM oms_order_item WHERE order_id IN (SELECT id FROM oms_order WHERE member_id = " + MEMBER_ID + ")",
                "DELETE FROM oms_order WHERE member_id = " + MEMBER_ID,
                "DELETE FROM oms_cart_item WHERE member_id = " + MEMBER_ID,
                "DELETE FROM ums_member_receive_address WHERE member_id = " + MEMBER_ID,
                "DELETE FROM ums_member WHERE id = " + MEMBER_ID,
                "DELETE FROM sms_coupon_history WHERE member_id = " + MEMBER_ID,
                // 🔴 批162：本类的商品关联夹具也要清干净（⛔ 不许把它留给同一容器里的别的 IT 类）
                "DELETE FROM sms_coupon_product_relation WHERE coupon_id BETWEEN " + COUPON_FROM + " AND " + COUPON_TO,
                "DELETE FROM sms_coupon WHERE id BETWEEN " + COUPON_FROM + " AND " + COUPON_TO);
        cartIds.clear();
    }

    // ===== 工装 =====

    private static void execute(String... sqls) throws Exception {
        try (Connection c = MallMysqlContainer.connect(); Statement s = c.createStatement()) {
            for (String sql : sqls) {
                s.execute(sql);
            }
        }
    }

    private static String queryScalar(String sql) throws Exception {
        try (Connection c = MallMysqlContainer.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static int discountColumnCount() throws Exception {
        return Integer.parseInt(queryScalar(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()"
                        + " AND TABLE_NAME = 'sms_coupon' AND COLUMN_NAME = 'discount'"));
    }

    private long newCart() {
        long id = cartSeq++;
        cartIds.add(id);
        MallMysqlContainer.update("INSERT INTO oms_cart_item (id, member_id, product_id, product_sku_id, quantity,"
                + " price, product_pic, product_name, product_sub_title, product_sku_code, member_nickname,"
                + " create_date, delete_status, product_category_id, product_brand, product_sn, product_attr)"
                + " SELECT " + id + ", " + MEMBER_ID + ", p.id, s.id, 1, s.price, p.pic, p.name, p.sub_title,"
                + " s.sku_code, 'it_b154', NOW(), 0, p.product_category_id, p.brand_name, p.product_sn, s.sp_data"
                + " FROM pms_product p JOIN pms_sku_stock s ON s.product_id = p.id WHERE s.id = " + SKU_ID);
        return id;
    }

    /** 满减券（{@code amount} 有值、{@code discount} 不写）+ 一条本人的未使用领取记录。 */
    private long newAmountCoupon(String amount) {
        long id = COUPON_FROM + couponSeq++;
        MallMysqlContainer.update(
                "INSERT INTO sms_coupon (id, type, name, platform, count, amount, per_limit, min_point,"
                        + " start_time, end_time, use_type, note, publish_count, use_count, receive_count, enable_time)"
                        + " VALUES (" + id + ", 0, 'IT-B154 满减券', 0, 10, " + amount + ", 1, 0,"
                        + " NOW() - INTERVAL 30 DAY, NOW() + INTERVAL 30 DAY, 0, 'it-b154', 10, 0, 0, NOW())",
                "INSERT INTO sms_coupon_history (coupon_id, member_id, coupon_code, member_nickname, get_type,"
                        + " create_time, use_status) VALUES (" + id + ", " + MEMBER_ID + ", 'ITB154" + id + "',"
                        + " 'it_b154', 1, NOW(), 0)");
        return id;
    }

    /** 折扣券（{@code discount} 有值、{@code amount} **为 NULL**）+ 领取记录；🔴 要求列已存在。 */
    private long newDiscountCoupon(String discount) {
        long id = COUPON_FROM + couponSeq++;
        MallMysqlContainer.update(
                "INSERT INTO sms_coupon (id, type, name, platform, count, amount, discount, per_limit, min_point,"
                        + " start_time, end_time, use_type, note, publish_count, use_count, receive_count, enable_time)"
                        + " VALUES (" + id + ", 0, 'IT-B154 折扣券', 0, 10, NULL, " + discount + ", 1, 0,"
                        + " NOW() - INTERVAL 30 DAY, NOW() + INTERVAL 30 DAY, 0, 'it-b154', 10, 0, 0, NOW())",
                "INSERT INTO sms_coupon_history (coupon_id, member_id, coupon_code, member_nickname, get_type,"
                        + " create_time, use_status) VALUES (" + id + ", " + MEMBER_ID + ", 'ITB154" + id + "',"
                        + " 'it_b154', 1, NOW(), 0)");
        return id;
    }

    /** 🔴 批162：这条商品关联的那张券 id 得先进 {@code allCouponIds}，否则 {@code listByProduct} 在 :252 提前回空表。 */
    private void grantToProduct(long couponId, long productId) {
        MallMysqlContainer.update("INSERT INTO sms_coupon_product_relation (coupon_id, product_id, product_name, product_sn)"
                + " SELECT " + couponId + ", p.id, p.name, p.product_sn FROM pms_product p WHERE p.id = " + productId);
    }

    /** 取夹具 SKU（{@code 163}）所属的商品 id —— 关联表要按它查。 */
    private long productIdOfFixtureSku() throws Exception {
        return Long.parseLong(queryScalar("SELECT p.id FROM pms_product p JOIN pms_sku_stock s ON s.product_id = p.id"
                + " WHERE s.id = " + SKU_ID));
    }

    private String token() throws Exception {
        String out = mockMvc.perform(post("/sso/login").param("username", USERNAME).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(out);
        assertTrue(m.find(), "登录没拿到 token，响应=" + out);
        return m.group(1);
    }

    private String body(long cartId, long couponId) {
        return "{\"cartIds\":[" + cartId + "],\"memberReceiveAddressId\":" + ADDRESS_ID
                + ",\"payType\":0,\"couponId\":" + couponId + "}";
    }

    private MvcResult generateOrder(String token, String json) throws Exception {
        return mockMvc.perform(post("/order/generateOrder").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json)).andReturn();
    }

    private static String codeOf(MvcResult r) throws Exception {
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(r.getResponse().getContentAsString());
        return m.find() ? m.group(1) : "NO-CODE:" + r.getResponse().getContentAsString();
    }

    private static long orderIdOf(MvcResult r) throws Exception {
        Matcher m = Pattern.compile("\"orderSn\":\"([^\"]+)\"").matcher(r.getResponse().getContentAsString());
        assertTrue(m.find(), "回执里没有 orderSn，响应=" + r.getResponse().getContentAsString());
        return Long.parseLong(queryScalar("SELECT id FROM oms_order WHERE order_sn='" + m.group(1) + "'"));
    }

    private static String money(String column, long orderId) throws Exception {
        return queryScalar("SELECT CAST(" + column + " AS CHAR) FROM oms_order WHERE id=" + orderId);
    }

    private static void assertMoneyClose(String actual, BigDecimal expected, String what) {
        BigDecimal diff = new BigDecimal(actual).subtract(expected).abs();
        assertTrue(diff.compareTo(TOLERANCE) <= 0,
                what + "：期望 " + expected.toPlainString() + "，实得 " + actual + "（差 " + diff.toPlainString() + " > 0.01）");
    }

    // ===== 第一半：未迁移库 =====

    @Test
    @Order(1)
    @DisplayName("批154 未迁移库：满减券下单金额逐字不变，且券列表响应里不出现 discount（读侧守卫：列不在就一次不引用）")
    void unmigratedLibraryKeepsAmountCouponsVerbatimAndNeverTouchesTheColumn() throws Exception {
        assertEquals(0, discountColumnCount(), "前置：这一半跑的时候 discount 列必须还不在库里");

        long couponId = newAmountCoupon("10.00");
        String token = token();

        // ① 券列表（listCart 内部会走 fillDiscounts ⇒ 探列 ⇒ 列不在就直接返回）
        MvcResult listed = mockMvc.perform(get("/member/coupon/list/cart/1").header("Authorization", "Bearer " + token))
                .andReturn();
        assertEquals("200", codeOf(listed), "券列表失败，响应=" + listed.getResponse().getContentAsString());
        assertTrue(listed.getResponse().getContentAsString().contains("IT-B154 满减券"),
                "券列表里必须有这张券（阳性对照），响应=" + listed.getResponse().getContentAsString());
        assertTrue(!listed.getResponse().getContentAsString().contains("discount"),
                "🔴 未迁移库里响应体不许出现 discount 字段（出现 = 有路径引用了这一列）");

        // ② 🔴 批161：C 端「我的券」这条读口是本批新接的 —— 未迁移库上它同样⛔ 不许引用该列
        //    （`getCouponList` 走 `SELECT c.*` + BaseResultMap，一旦把 discount 写进那份映射，
        //     未迁移库上**每一次查我的券**都会 Unknown column）
        //    ⚠️ 必须在下单**之前**读：下单会把这张券的 use_status 改成 1 ⇒ 它就不在未使用列表里了
        //       （第一版我把这格放在下单之后，读到的是 data:[] —— 那是夹具时序错，不是产品缺陷）
        MvcResult mine = mockMvc.perform(get("/member/coupon/list").param("useStatus", "0")
                .header("Authorization", "Bearer " + token)).andReturn();
        assertEquals("200", codeOf(mine), "未迁移库上「我的券」必须照常 200，响应=" + mine.getResponse().getContentAsString());
        String mineBody = mine.getResponse().getContentAsString();
        assertTrue(mineBody.contains("IT-B154 满减券"), "阳性对照：那张满减券得在未使用列表里，响应=" + mineBody);
        assertTrue(!mineBody.contains("discount"),
                "🔴 未迁移库上响应不许出现 discount（出现 = 有路径引用了这一列）");

        // ③ 🔴 批162：未迁移库上「可领券」这条新接的读口同样不许把库打崩（这里列的是券本身，与下单无关）
        long productForClaim = productIdOfFixtureSku();
        grantToProduct(couponId, productForClaim);
        MvcResult claimableResp = mockMvc.perform(get("/member/coupon/listByProduct/" + productForClaim)
                .header("Authorization", "Bearer " + token)).andReturn();
        assertEquals("200", codeOf(claimableResp), "未迁移库上「可领券」必须照常 200，响应=" + claimableResp.getResponse().getContentAsString());
        String claimableBody = claimableResp.getResponse().getContentAsString();
        assertTrue(claimableBody.contains("IT-B154 满减券"), "阳性对照：那张满减券得在可领券列表里，响应=" + claimableBody);
        assertTrue(!claimableBody.contains("discount"),
                "🔴 未迁移库上「可领券」响应不许出现 discount（出现 = 引用了这一列 ⇒ 每次查这页都 Unknown column）");

        // ④ 满减券下单：券额 == 面额，逐字不变
        long cartId = newCart();
        MvcResult placed = generateOrder(token, body(cartId, couponId));
        assertEquals("200", codeOf(placed), "下单失败，响应=" + placed.getResponse().getContentAsString());
        long orderId = orderIdOf(placed);
        assertEquals("10.00", money("coupon_amount", orderId), "满减券的券额必须仍等于面额（改前逐字不变）");
    }

    // ===== 第二半：迁移后 =====

    @Test
    @Order(2)
    @DisplayName("批154 迁移后：折扣券按 总价×(1−d/10) 抵扣、分摊之和 == 券额、实付 == 总价−券额；满减券照旧（阳性对照）")
    void discountCouponDeductsByPercentAndAllocatesAcrossItems() throws Exception {
        boolean added = false;
        try {
            if (discountColumnCount() == 0) {
                execute("ALTER TABLE sms_coupon ADD COLUMN discount decimal(4,2) NULL DEFAULT NULL"
                        + " COMMENT 'it fixture: 折扣（1.00~9.90，8.50 = 八五折）' AFTER amount");
                added = true;
            }
            assertEquals(1, discountColumnCount(), "前置：这一半跑的时候列必须在");

            String token = token();

            // ① 折扣券 8.50（八五折 ⇒ 减 15%）
            long discountCouponId = newDiscountCoupon("8.50");
            long cart1 = newCart();
            MvcResult placed = generateOrder(token, body(cart1, discountCouponId));
            assertEquals("200", codeOf(placed), "折扣券下单失败，响应=" + placed.getResponse().getContentAsString());
            long orderId = orderIdOf(placed);

            BigDecimal total = new BigDecimal(money("total_amount", orderId));
            BigDecimal expectedBenefit = total.multiply(new BigDecimal("0.15")).setScale(2, RoundingMode.HALF_EVEN);
            assertMoneyClose(money("coupon_amount", orderId), expectedBenefit,
                    "🔴 折扣券的券额必须是 总价 × (1 − 8.50/10)");
            assertMoneyClose(money("pay_amount", orderId), total.subtract(expectedBenefit),
                    "实付必须是 总价 − 券额（本单无运费/无促销/无积分）");

            // 🔴 分摊自证：订单项上的 couponAmount 之和（× 数量）必须等于订单券额
            String itemSum = queryScalar("SELECT CAST(IFNULL(SUM(coupon_amount * product_quantity), 0) AS CHAR)"
                    + " FROM oms_order_item WHERE order_id = " + orderId);
            assertMoneyClose(itemSum, new BigDecimal(money("coupon_amount", orderId)),
                    "🔴 分摊到订单项之和必须等于券优惠总额（纸面 §5 判据②）");

            // ② 阳性对照：同一库、同一条链路，满减券照旧 == 面额
            long amountCouponId = newAmountCoupon("10.00");
            long cart2 = newCart();
            MvcResult placed2 = generateOrder(token, body(cart2, amountCouponId));
            assertEquals("200", codeOf(placed2), "满减券下单失败，响应=" + placed2.getResponse().getContentAsString());
            long orderId2 = orderIdOf(placed2);
            assertEquals("10.00", money("coupon_amount", orderId2),
                    "满减券的券额必须仍等于面额（分岔不许碰满减那一支）");

            // ③ 🔴 批161：C 端「我的券」读口把折扣带出来 —— 这一格证的是**映射层前提**，桩测证不到：
            //    `getCouponList` 虽然 `SELECT c.*`，但 resultMap 是 `SmsCouponMapper.BaseResultMap`
            //    （批152 刻意没往里加 discount）⇒ 改前这一页拿到的折扣**恒缺**，顾客把八五折券看成 0 元券。
            //    用一张**未使用**的新折扣券（前面那两张都被 generateOrder 消费掉了 ⇒ use_status=1 不在这个列表里）
            newDiscountCoupon("7.00");
            MvcResult mine = mockMvc.perform(get("/member/coupon/list").param("useStatus", "0")
                    .header("Authorization", "Bearer " + token)).andReturn();
            assertEquals("200", codeOf(mine), "我的券列表失败，响应=" + mine.getResponse().getContentAsString());
            String mineBody = mine.getResponse().getContentAsString();
            assertTrue(mineBody.contains("IT-B154 折扣券"), "阳性对照：这张折扣券得在列表里，响应=" + mineBody);
            Matcher discountMatched = Pattern.compile("\"discount\":\\s*([0-9.]+)").matcher(mineBody);
            assertTrue(discountMatched.find(),
                    "🔴 响应里必须有 discount 的值（改前 resultMap 不映射这一列 ⇒ portal 的 NON_NULL 口径下整格都不出现），响应=" + mineBody);
            assertEquals("7.00", discountMatched.group(1), "折扣值必须是库里那一格");

            // ④ 🔴 批162：批161 唯一那条真实修复（`listByProduct` 走 Base_Column_List ⇒ 列真不在结果集里）
            //    桩测只证到服务层接点，SQL+MVC 那一层在这里补：给一张**未使用的折扣券**挂上商品关联，
            //    再打真 HTTP ⇒ 响应必须带出 6.00（改前 selectByExample 的列清单里没有 discount ⇒ 恒缺这一格）
            long productForCoupon = productIdOfFixtureSku();
            long claimable = newDiscountCoupon("6.00");
            grantToProduct(claimable, productForCoupon);
            MvcResult claimableResp = mockMvc.perform(get("/member/coupon/listByProduct/" + productForCoupon)
                    .header("Authorization", "Bearer " + token)).andReturn();
            assertEquals("200", codeOf(claimableResp), "可领券列表失败，响应=" + claimableResp.getResponse().getContentAsString());
            String claimableBody = claimableResp.getResponse().getContentAsString();
            assertTrue(claimableBody.contains("IT-B154 折扣券"), "阳性对照：这张券得在可领券列表里，响应=" + claimableBody);
            java.util.List<String> discounts = new ArrayList<>();
            Matcher dm2 = Pattern.compile("\"discount\":\\s*([0-9.]+)").matcher(claimableBody);
            while (dm2.find()) {
                discounts.add(dm2.group(1));
            }
            assertTrue(discounts.contains("6.00"),
                    "🔴 「可领券」里那张 6.00 的折扣券必须带出折扣值（改前 Base_Column_List 不含该列 ⇒ 恒缺），实得=" + discounts);
        } finally {
            removeAll();
            if (added && discountColumnCount() == 1) {
                execute("ALTER TABLE sms_coupon DROP COLUMN discount");
            }
        }
    }
}
