package com.dev.mall.portal.it;

import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.portal.order.service.OrderSubmitIdempotentGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 下单链路的两条核心契约：<b>试算（/order/calcAmount）与真实下单算出的应付金额逐分相等</b>、
 * <b>同一个幂等键（请求头 X-Mall-Order-Idem）连点两次只生成一单并回首单 id，换一个键才生成第二单</b>。
 *
 * <p>为什么必须真下单：这两条契约在只 mock 计算层时都恒成立 —— 只有用 {@code /order/generateOrder}
 * 真下一单并回读 {@code oms_order}，才验得出「两个端点算的钱一样」与「挡的是键不是手速」。
 *
 * <p>夹具固定用 {@code product 36 / sku 163}，约束有二：
 * 一是该商品 {@code promotion_type = 0}，避开单品促销路径要求 sku 有 promotion_price 否则空指针的缺陷；
 * 二是绝不碰 {@code pms_sku_stock} 中 id=98/102 那两行 lock_stock 为负、刻意保留用于对账的脏数据 ——
 * 下单会通过 {@code lockSkuStock} 真实修改库存，碰它们就等于毁掉这批数据。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b30p1-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
        // /order/paySuccess 属于 dev-only 运维口，默认不注册映射；这里打开才能在测试里模拟支付成功
        "mall.order.dev-endpoints.enabled=true",
})
@AutoConfigureMockMvc
class OrderCalcAndIdempotencyIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b30p1-" + UUID.randomUUID();
    private static final long MEMBER_ID = 997_801L;
    private static final String USERNAME = "it_p1_user";
    private static final String PASSWORD = "it-p1-" + Long.toHexString(System.nanoTime());
    private static final long ADDRESS_ID = 997801L;
    private static final long PRODUCT_ID = 36L;
    private static final long SKU_ID = 163L;
    /** 本类自铺的"已下架商品"固定落在这段 id；清理时按段删，绝不碰种子商品 */
    private static final long OFFSHELF_PRODUCT_ID = 997960L;
    private static final long OFFSHELF_SKU_ID = 997961L;
    /** 每条用例一枚新购物车行（下单会把用过的购物车行删掉） */
    private final java.util.List<Long> cartIds = new java.util.ArrayList<>();
    private final java.util.List<String> idemKeys = new java.util.ArrayList<>();
    private int cartSeq = 997810;
    /** 本类自铺的券一律落在 997901~997999 这段，删除时按段删，绝不碰种子券 27~31 */
    private int couponSeq = 997901;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private org.springframework.data.redis.core.StringRedisTemplate redis;
    @Autowired
    private OmsOrderMapper orderMapper;
    /** 会员缓存可能在别的用例里留下旧实体（缓存读优先于 DB），新用例起手先删掉，确保读到本用例铺的数据 */
    @Autowired
    private com.dev.mall.portal.member.service.UmsMemberCacheService memberCacheService;
    @Value("${redis.database}")
    private String redisDatabase;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void fixtures() {
        removeAll();
        MallMysqlContainer.update(
                "INSERT INTO ums_member (id, username, password, nickname, phone, status, member_level_id, growth, integration, create_time)"
                        + " VALUES (" + MEMBER_ID + ", '" + USERNAME + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                        + "', '" + USERNAME + "', '199000997801', 1, 1, 0, 1000, NOW())",
                // ums_member_receive_address 的真实表结构里没有 create_time 这一列，插入语句不能带它
                "INSERT INTO ums_member_receive_address (id, member_id, name, phone_number, default_status, province,"
                        + " city, region, detail_address, post_code)"
                        + " VALUES (" + ADDRESS_ID + ", " + MEMBER_ID + ", 'IT 收件人', '199000997801', 1,"
                        + " '北京', '北京市', '朝阳区', 'IT 路 1 号', '100000')");
    }

    @AfterEach
    void cleanup() {
        removeAll();
        for (String key : idemKeys) {
            redis.delete(redisDatabase + ":order:idem:" + MEMBER_ID + ":" + key);
        }
        idemKeys.clear();
    }

    private void removeAll() {
        MallMysqlContainer.update(
                "DELETE FROM oms_order_item WHERE order_id IN (SELECT id FROM oms_order WHERE member_id = " + MEMBER_ID + ")",
                "DELETE FROM oms_order WHERE member_id = " + MEMBER_ID,
                "DELETE FROM oms_cart_item WHERE member_id = " + MEMBER_ID,
                "DELETE FROM ums_member_receive_address WHERE member_id = " + MEMBER_ID,
                "DELETE FROM ums_member WHERE id = " + MEMBER_ID,
                // 券的清理必须排在会员之后、且按 id 段删：种子券 27~31 与别的会员的领取记录一行都不许碰
                "DELETE FROM sms_coupon_history WHERE member_id = " + MEMBER_ID,
                "DELETE FROM sms_coupon_product_relation WHERE coupon_id BETWEEN 997901 AND 997999",
                "DELETE FROM sms_coupon WHERE id BETWEEN 997901 AND 997999",
                // 本类自铺的合成商品同样按段删（997960~997979 这段是本类的，种子商品一行不碰）
                "DELETE FROM pms_sku_stock WHERE id BETWEEN 997960 AND 997979",
                "DELETE FROM pms_product WHERE id BETWEEN 997960 AND 997979",
                // 支付入账用例会把种子商品 36 的赠送成长值/积分抬成非 0，这里每轮复位回种子值 0/0
                //（对没改它的用例等价：种子本来就是 0/0，且入账用例已有"入账前 = 0"的前置断言）
                "UPDATE pms_product SET gift_growth = 0, gift_point = 0 WHERE id = " + PRODUCT_ID);
        cartIds.clear();
    }

    /** 新购物车行（下单后会被删，所以每一步都要新的一枚） */
    private long newCart() {
        return newCartFor(SKU_ID);
    }

    private long newCartFor(long skuId) {
        long id = cartSeq++;
        cartIds.add(id);
        // 购物车行的商品字段一律从库里 SELECT 出来，不手抄：手抄会漏列（本类初版就栽在这里 ——
        // oms_cart_item 没有 product_price 这一列，促销计算读的是 price 列加上 sku 那边的价格）
        MallMysqlContainer.update("INSERT INTO oms_cart_item (id, member_id, product_id, product_sku_id, quantity,"
                + " price, product_pic, product_name, product_sub_title, product_sku_code, member_nickname,"
                + " create_date, delete_status, product_category_id, product_brand, product_sn, product_attr)"
                + " SELECT " + id + ", " + MEMBER_ID + ", p.id, s.id, 1, s.price, p.pic, p.name, p.sub_title,"
                + " s.sku_code, 'it_p1', NOW(), 0, p.product_category_id, p.brand_name, p.product_sn, s.sp_data"
                + " FROM pms_product p JOIN pms_sku_stock s ON s.product_id = p.id WHERE s.id = " + skuId);
        return id;
    }

    /**
     * 铺一张「此刻可用」的券 + 一条本人的未使用领取记录。
     * 种子券 27~31 的 end_time 全在 2023 年，{@code now.before(endTime)} 恒为假，一条都用不了，
     * 所以涉及券的用例只能自铺。
     *
     * @param useType   0 全场通用 / 2 指定商品（走 sms_coupon_product_relation）
     * @param productId useType=2 时关联的商品 id；null = 不写关联行
     */
    private long newCoupon(int useType, String amount, String minPoint, Long productId) {
        long id = couponSeq++;
        MallMysqlContainer.update(
                "INSERT INTO sms_coupon (id, type, name, platform, count, amount, per_limit, min_point,"
                        + " start_time, end_time, use_type, note, publish_count, use_count, receive_count, enable_time)"
                        // 时间窗给 ±30 天：容器是 UTC、JVM 是 +08，只差 8 小时的窗口会被时区偏差误判成过期，造成无谓的测试失败
                        + " VALUES (" + id + ", 0, 'IT 券 " + useType + "', 0, 10, " + amount + ", 1, " + minPoint + ","
                        + " NOW() - INTERVAL 30 DAY, NOW() + INTERVAL 30 DAY, " + useType + ", 'it', 10, 0, 0, NOW())",
                "INSERT INTO sms_coupon_history (coupon_id, member_id, coupon_code, member_nickname, get_type,"
                        + " create_time, use_status) VALUES (" + id + ", " + MEMBER_ID + ", 'IT" + id + "', 'it_p1', 1, NOW(), 0)");
        if (productId != null) {
            MallMysqlContainer.update("INSERT INTO sms_coupon_product_relation (coupon_id, product_id, product_name, product_sn)"
                    + " VALUES (" + id + ", " + productId + ", 'IT 关联商品', 'it-sn')");
        }
        return id;
    }

    /** 领取记录的使用状态：0 未使用 / 1 已使用（下单会把券置成 1） */
    private String couponUseStatus(long couponId) throws Exception {
        return queryScalar("SELECT use_status FROM sms_coupon_history WHERE coupon_id=" + couponId
                + " AND member_id=" + MEMBER_ID);
    }

    private String body(long cartId, Long couponId, Integer useIntegration) {
        return "{\"cartIds\":[" + cartId + "],\"memberReceiveAddressId\":" + ADDRESS_ID
                + ",\"payType\":0"
                + (couponId == null ? "" : ",\"couponId\":" + couponId)
                + (useIntegration == null ? "" : ",\"useIntegration\":" + useIntegration) + "}";
    }

    private String token() throws Exception {
        String out = mockMvc.perform(post("/sso/login").param("username", USERNAME).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(out);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", out).isTrue();
        return m.group(1);
    }

    private MvcResult calcAmount(String token, String json) throws Exception {
        return mockMvc.perform(post("/order/calcAmount").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json)).andReturn();
    }

    private MvcResult generateOrder(String token, String json, String idemKey) throws Exception {
        var builder = post("/order/generateOrder").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json);
        if (idemKey != null) {
            idemKeys.add(idemKey);
            builder = builder.header("X-Mall-Order-Idem", idemKey);
        }
        return mockMvc.perform(builder).andReturn();
    }

    private static String codeOf(MvcResult r) throws Exception {
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(r.getResponse().getContentAsString());
        return m.find() ? m.group(1) : "NO-CODE:" + r.getResponse().getContentAsString();
    }

    private static String jsonField(MvcResult r, String name) throws Exception {
        Matcher m = Pattern.compile("\"" + name + "\":(\"[^\"]*\"|[0-9.]+|true|false|null)")
                .matcher(r.getResponse().getContentAsString());
        return m.find() ? m.group(1).replace("\"", "") : null;
    }

    /** 裸 JDBC 回读，不经过被测的 MyBatis 映射 */
    private static String queryScalar(String sql) throws Exception {
        try (Connection c = MallMysqlContainer.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private String payAmountOfOrder(long orderId) throws Exception {
        return queryScalar("SELECT CAST(pay_amount AS CHAR) FROM oms_order WHERE id=" + orderId);
    }

    /**
     * 下单回执里的订单 id 走 {@code orderSn} 反查。
     * 不去 JSON 里抓 {@code "id"}：回执是 {@code {order:{...}, orderItemList:[...]}}，而 HashMap 的序列化顺序
     * 不保证，"第一个 id 就是订单 id" 只是猜测；orderSn 唯一且字段名不撞，反查才可靠。
     */
    private long orderIdOf(MvcResult r) throws Exception {
        String sn = jsonField(r, "orderSn");
        assertThat(sn).as("回执里没有 orderSn，响应=%s", r.getResponse().getContentAsString()).isNotNull();
        return Long.parseLong(queryScalar("SELECT id FROM oms_order WHERE order_sn='" + sn + "'"));
    }

    private int orderCount() throws Exception {
        return Integer.parseInt(queryScalar("SELECT COUNT(*) FROM oms_order WHERE member_id=" + MEMBER_ID));
    }

    // ===== 金额契约：试算与下单逐分相等 =====
    @Test
    @DisplayName("N-6 判据③：calcAmount.payAmount 与下单后 oms_order.pay_amount 逐分相等（且这一单真有积分抵扣）")
    void previewAmountEqualsStoredOrderAmount() throws Exception {
        String token = token();
        long cart = newCart();
        // 必须带一笔真实抵扣：无券无积分的夹具下「试算==下单」恒成立，把抵扣逻辑改坏这条测试照样全过。
        // 积分规则（种子数据）：100 积分抵 1 元、单笔上限 50%、最小使用单位 100
        //（ums_integration_consume_setting id=1 = 100/50/100/1），因此用 200 积分抵 2.00 元。
        String json = body(cart, null, 200);

        MvcResult preview = calcAmount(token, json);
        assertThat(codeOf(preview)).as("试算失败，响应=%s", preview.getResponse().getContentAsString()).isEqualTo("200");
        String previewPay = jsonField(preview, "payAmount");
        String cartPrice = queryScalar("SELECT CAST(price AS CHAR) FROM oms_cart_item WHERE id=" + cart);
        assertThat(new java.math.BigDecimal(previewPay))
                .as("🔴 反恒真前置：抵扣必须真的发生（否则相等断言没对象）")
                .isLessThan(new java.math.BigDecimal(cartPrice));
        // 金额一律按数值比：试算出来的是未舍入的计算值（实测出现过 2.00000），落库才按 decimal(10,2) 舍入
        assertThat(new java.math.BigDecimal(jsonField(preview, "integrationAmount")))
                .as("抵扣额（100 积分 = 1 元 ⇒ 200 积分抵 2 元）").isEqualByComparingTo("2");
        assertThat(jsonField(preview, "integration")).as("实际抵掉的积分数").isEqualTo("200");

        MvcResult placed = generateOrder(token, json, "it-p1-eq-0001");
        assertThat(codeOf(placed)).as("下单失败，响应=%s", placed.getResponse().getContentAsString()).isEqualTo("200");
        assertSameMoney(payAmountOfOrder(orderIdOf(placed)), previewPay);
    }

    /** 逐分相等：比的是金额数值（落库按 decimal(10,2) 舍入，试算是未舍入的计算值，所以不能比字符串） */
    private static void assertSameMoney(String fromDb, String fromPreview) {
        assertThat(new java.math.BigDecimal(fromDb).setScale(2, java.math.RoundingMode.HALF_UP))
                .as("🔴 试算与下单不同源就会漂（改前正是两套算法：结算页只算 total − promotion）")
                .isEqualByComparingTo(new java.math.BigDecimal(fromPreview).setScale(2, java.math.RoundingMode.HALF_UP));
    }

    // ===== 券抵扣端到端（金额契约的券分支）=====
    @Test
    @DisplayName("N-6 判据③-券（全场通用券）：couponAmount 恰等于面额、试算与下单逐分相等、落库 coupon_id/use_status 都对")
    void wholeOrderCouponIsAllocatedAndBothPathsAgree() throws Exception {
        String token = token();
        long cart = newCart();
        long coupon = newCoupon(0, "10.00", "0.00", null);
        String json = body(cart, coupon, null);
        java.math.BigDecimal total = new java.math.BigDecimal(
                queryScalar("SELECT CAST(price AS CHAR) FROM oms_cart_item WHERE id=" + cart));

        MvcResult preview = calcAmount(token, json);
        assertThat(codeOf(preview)).as("试算失败，响应=%s", preview.getResponse().getContentAsString()).isEqualTo("200");
        // 用绝对值断言而不是「两边相等」：共用段一旦把券分摊改坏，两边照样相等，
        // 只有「券必须真的减掉 10 元」这种断言才能暴露问题。
        assertThat(new java.math.BigDecimal(jsonField(preview, "couponAmount")))
                .as("券分摊结果必须等于面额 10.00").isEqualByComparingTo("10.00");
        assertThat(new java.math.BigDecimal(jsonField(preview, "payAmount")))
                .as("payAmount = 总额 − 券面额").isEqualByComparingTo(total.subtract(new java.math.BigDecimal("10.00")));
        assertThat(new java.math.BigDecimal(jsonField(preview, "payAmount")))
                .as("🔴 反恒真前置：这一单必须真被券减了钱").isLessThan(total);

        MvcResult placed = generateOrder(token, json, "it-p1-coupon-all-01");
        assertThat(codeOf(placed)).as("下单失败，响应=%s", placed.getResponse().getContentAsString()).isEqualTo("200");
        long orderId = orderIdOf(placed);
        assertSameMoney(payAmountOfOrder(orderId), jsonField(preview, "payAmount"));
        assertThat(new java.math.BigDecimal(queryScalar(
                "SELECT CAST(coupon_amount AS CHAR) FROM oms_order WHERE id=" + orderId)))
                .as("落库的 coupon_amount 也必须就是面额").isEqualByComparingTo("10.00");
        assertThat(queryScalar("SELECT CAST(coupon_id AS CHAR) FROM oms_order WHERE id=" + orderId))
                .as("订单要记得用的是哪张券").isEqualTo(String.valueOf(coupon));
        assertThat(couponUseStatus(coupon)).as("券必须被真消耗掉（use_status 0→1）").isEqualTo("1");
        // 核销时必须把券挂到这一单上（修复前为 NULL，会员侧「领取记录·用在哪单」列永远显示 —）
        assertThat(queryScalar("SELECT CAST(order_id AS CHAR) FROM sms_coupon_history WHERE coupon_id=" + coupon
                + " AND member_id=" + MEMBER_ID))
                .as("P-36：核销后领取记录要记得用在哪单").isEqualTo(String.valueOf(orderId));
        assertThat(queryScalar("SELECT order_sn FROM sms_coupon_history WHERE coupon_id=" + coupon
                + " AND member_id=" + MEMBER_ID))
                .as("P-36：订单号要与订单表那一行逐字相同")
                .isEqualTo(queryScalar("SELECT order_sn FROM oms_order WHERE id=" + orderId));
    }

    @Test
    @DisplayName("P-36 判据：会员取消订单（退券）必须把券上的 order_id/order_sn 清回 NULL，否则「用在哪单」会一直挂着这张已关闭的单")
    void cancellingOrderClearsCouponOrderBinding() throws Exception {
        String token = token();
        long cart = newCart();
        long coupon = newCoupon(0, "10.00", "0.00", null);

        MvcResult placed = generateOrder(token, body(cart, coupon, null), "it-p36-cancel-01");
        assertThat(codeOf(placed)).as("下单失败，响应=%s", placed.getResponse().getContentAsString()).isEqualTo("200");
        long orderId = orderIdOf(placed);
        // 前置校验：先证这一轮确实挂上了（否则"清回 NULL"可能只是它本来就没写）
        assertThat(couponUseStatus(coupon)).as("前置：券要先被核销").isEqualTo("1");
        assertThat(queryScalar("SELECT CAST(order_id AS CHAR) FROM sms_coupon_history WHERE coupon_id=" + coupon
                + " AND member_id=" + MEMBER_ID))
                .as("前置：退券之前这一列必须是有值的").isEqualTo(String.valueOf(orderId));

        MvcResult cancelled = mockMvc.perform(post("/order/cancelUserOrder").header("Authorization", "Bearer " + token)
                .param("orderId", String.valueOf(orderId))).andReturn();
        assertThat(codeOf(cancelled)).as("取消失败，响应=%s", cancelled.getResponse().getContentAsString()).isEqualTo("200");

        assertThat(couponUseStatus(coupon)).as("退券后 use_status 回 0").isEqualTo("0");
        assertThat(queryScalar("SELECT order_id FROM sms_coupon_history WHERE coupon_id=" + coupon
                + " AND member_id=" + MEMBER_ID))
                .as("🔴 退券必须把 order_id 清回 NULL").isNull();
        assertThat(queryScalar("SELECT order_sn FROM sms_coupon_history WHERE coupon_id=" + coupon
                + " AND member_id=" + MEMBER_ID))
                .as("🔴 退券必须把 order_sn 清回 NULL").isNull();
    }

    @Test
    @DisplayName("N-6 判据③-券（指定商品券，走 product_relation）：关联命中车里那个商品 ⇒ 与全场券同形状；关联指到别的商品 ⇒ 明确拒且不吃券")
    void productScopedCouponReadsTheRelationTableBothWays() throws Exception {
        String token = token();
        // ① 正向场景：关联行指向车里那个商品，券可用，减 10 元
        long cartA = newCart();
        long couponOk = newCoupon(2, "10.00", "0.00", PRODUCT_ID);
        MvcResult ok = calcAmount(token, body(cartA, couponOk, null));
        assertThat(codeOf(ok)).as("响应=%s", ok.getResponse().getContentAsString()).isEqualTo("200");
        assertThat(new java.math.BigDecimal(jsonField(ok, "couponAmount")))
                .as("指定商品券也得减出面额").isEqualByComparingTo("10.00");

        // ② 反向场景：形状完全一样，只把关联行指到另一个商品，券必须不可用（而不是静默当 0 元券）
        long cartB = newCart();
        long couponBad = newCoupon(2, "10.00", "0.00", PRODUCT_ID + 500L);
        MvcResult bad = calcAmount(token, body(cartB, couponBad, null));
        String badBody = bad.getResponse().getContentAsString();
        assertThat(codeOf(bad)).as("关联不匹配的券竟然可用，响应=%s", badBody).isEqualTo("500");
        assertThat(badBody).as("要指得出原因是券不可用").contains("该优惠券不可用");
        assertThat(orderCount()).as("拒单这一趟一单都不许生成").isZero();
        assertThat(couponUseStatus(couponBad)).as("被拒的那张券不许被消耗").isEqualTo("0");
    }

    // ===== 幂等契约：同键只一单，换键才两单 =====
    @Test
    @DisplayName("N-7 判据④：同一 idem 键连点两次只生成一单并回首单 id；换一个键才生成第二单（证明挡的是键不是手速）")
    void sameKeyYieldsOneOrderAndAnotherKeyYieldsTwo() throws Exception {
        String token = token();
        long cart = newCart();
        String json = body(cart, null, null);

        MvcResult first = generateOrder(token, json, "it-p1-idem-0001");
        assertThat(codeOf(first)).as("首单失败，响应=%s", first.getResponse().getContentAsString()).isEqualTo("200");
        long firstId = orderIdOf(first);
        assertThat(orderCount()).as("前置：首单确实落库了").isEqualTo(1);

        // 第二次：同键。购物车行已被首单消费掉，如果幂等校验没挡住，这次请求会因为空车而失败；
        // 正确行为是"回首单 id + duplicated"，根本不走到购物车
        MvcResult second = generateOrder(token, json, "it-p1-idem-0001");
        assertThat(codeOf(second)).as("重复请求应当是成功回执而不是报错，响应=%s", second.getResponse().getContentAsString())
                .isEqualTo("200");
        assertThat(jsonField(second, "duplicated")).isEqualTo("true");
        assertThat(jsonField(second, "orderId")).isEqualTo(String.valueOf(firstId));
        assertThat(orderCount()).as("🔴 同键两次生成两单 = 幂等门没生效").isEqualTo(1);

        // 换一个键 + 新购物车行 ⇒ 必须生成第二单
        MvcResult third = generateOrder(token, body(newCart(), null, null), "it-p1-idem-0002");
        assertThat(codeOf(third)).as("换键被拒说明挡的是键之外的东西，响应=%s", third.getResponse().getContentAsString())
                .isEqualTo("200");
        assertThat(jsonField(third, "duplicated")).isNull();
        assertThat(orderIdOf(third)).as("换键必须是一枚新单").isNotEqualTo(firstId);
        assertThat(orderCount()).as("换键后应当有两单").isEqualTo(2);
    }

    // ===== 不带请求头 = 保持旧行为（H5 前端现在就不带这个头）=====
    @Test
    @DisplayName("N-7 兼容性：不带 X-Mall-Order-Idem 时不启用幂等，两次请求各成一单（H5 现状的形状）")
    void absentHeaderKeepsOldBehaviour() throws Exception {
        String token = token();
        assertThat(codeOf(generateOrder(token, body(newCart(), null, null), null))).isEqualTo("200");
        MvcResult second = generateOrder(token, body(newCart(), null, null), null);
        assertThat(codeOf(second)).as("没带键就被拒 = 把新特性变成了旧客户端的破坏性变更").isEqualTo("200");
        assertThat(jsonField(second, "duplicated")).isNull();
        assertThat(orderCount()).isEqualTo(2);
        assertThat(queryScalar("SELECT COUNT(submit_request_no) FROM oms_order WHERE member_id=" + MEMBER_ID))
                .as("H5 不带请求头 ⇒ 请求号列保持 NULL，唯一索引不拦 H5").isEqualTo("0");
    }

    // ===== R-P4-4：请求号落列；Redis 闸门丢了仍靠 DB 回头查回首单 =====
    @Test
    @DisplayName("R-P4-4 判据①：带头下单把请求号写进 submit_request_no；Redis 键被删后再发同号仍回首单、只有一单")
    void submitRequestNoPersistedAndReplayedAfterRedisKeyLost() throws Exception {
        String token = token();
        String key = "it-p4-4-idem-0001";
        MvcResult first = generateOrder(token, body(newCart(), null, null), key);
        assertThat(codeOf(first)).isEqualTo("200");
        long firstId = orderIdOf(first);
        assertThat(queryScalar("SELECT submit_request_no FROM oms_order WHERE id=" + firstId))
                .as("请求号原值应落列").isEqualTo(key);

        // 模拟 Redis 幂等键丢失/过期：删掉键后再发同号（购物车行已消费，若没拦早就会走空车失败）
        redis.delete(redisDatabase + ":order:idem:" + MEMBER_ID + ":" + key);
        MvcResult replay = generateOrder(token, body(newCart(), null, null), key);
        assertThat(codeOf(replay)).as("重放应回首单而不是再建单，响应=%s", replay.getResponse().getContentAsString())
                .isEqualTo("200");
        assertThat(jsonField(replay, "duplicated")).isEqualTo("true");
        assertThat(jsonField(replay, "orderId")).isEqualTo(String.valueOf(firstId));
        assertThat(orderCount()).as("同请求号始终只有一单").isEqualTo(1);
    }

    @Test
    @DisplayName("R-P4-4 判据②：并发两笔同请求号只落一单（恰有一笔真建单，另一笔回首单或业务失败）")
    void concurrentSameSubmitRequestNoCreatesOneOrder() throws Exception {
        String token = token();
        String key = "it-p4-4-conc-0001";
        String json1 = body(newCart(), null, null);
        String json2 = body(newCart(), null, null);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        try {
            java.util.concurrent.Future<MvcResult> f1 = pool.submit(() -> {
                start.await();
                return mockMvc.perform(post("/order/generateOrder")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Mall-Order-Idem", key)
                        .contentType(MediaType.APPLICATION_JSON).content(json1)).andReturn();
            });
            java.util.concurrent.Future<MvcResult> f2 = pool.submit(() -> {
                start.await();
                return mockMvc.perform(post("/order/generateOrder")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Mall-Order-Idem", key)
                        .contentType(MediaType.APPLICATION_JSON).content(json2)).andReturn();
            });
            start.countDown();
            MvcResult r1 = f1.get(30, java.util.concurrent.TimeUnit.SECONDS);
            MvcResult r2 = f2.get(30, java.util.concurrent.TimeUnit.SECONDS);
            idemKeys.add(key);
            String body1 = r1.getResponse().getContentAsString();
            String body2 = r2.getResponse().getContentAsString();
            assertThat(orderCount()).as("带头的并发请求只能落一单（响应一=%s，响应二=%s）", body1, body2)
                    .isEqualTo(1);
            boolean fresh1 = "200".equals(codeOf(r1)) && jsonField(r1, "duplicated") == null;
            boolean fresh2 = "200".equals(codeOf(r2)) && jsonField(r2, "duplicated") == null;
            assertThat(fresh1 ^ fresh2).as("恰有一笔请求真正建单（响应一=%s，响应二=%s）", body1, body2)
                    .isTrue();
            MvcResult fresh = fresh1 ? r1 : r2;
            MvcResult other = fresh1 ? r2 : r1;
            long createdId = orderIdOf(fresh);
            assertThat(queryScalar("SELECT submit_request_no FROM oms_order WHERE id=" + createdId))
                    .as("真正建单的那笔请求号要原样落列").isEqualTo(key);
            if ("200".equals(codeOf(other))) {
                assertThat(jsonField(other, "duplicated")).as("另一笔若成功只能回首单，响应=%s",
                        other.getResponse().getContentAsString()).isEqualTo("true");
                assertThat(jsonField(other, "orderId")).isEqualTo(String.valueOf(createdId));
            } else {
                assertThat(codeOf(other)).as("另一笔若是拒绝只能是业务失败，响应=%s",
                        other.getResponse().getContentAsString()).isEqualTo("500");
                assertThat(other.getResponse().getContentAsString())
                        .as("拒绝文案应说明正在处理中或重复提交").containsAnyOf("正在处理中", "订单重复提交");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("R-P4-4 判据③：数据库唯一索引直测——同(会员,请求号)第二行被拒，不同请求号仍可入")
    void submitRequestNoUniqueIndexRejectsDuplicateRow() throws Exception {
        String token = token();
        String key = "it-p4-4-uk-0001";
        MvcResult first = generateOrder(token, body(newCart(), null, null), key);
        assertThat(codeOf(first)).as("前置：首单要成功落库，响应=%s", first.getResponse().getContentAsString())
                .isEqualTo("200");
        assertThat(queryScalar("SELECT CONCAT(MIN(NON_UNIQUE), '|', GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX))"
                + " FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()"
                + " AND TABLE_NAME = 'oms_order' AND INDEX_NAME = 'uk_member_submit_request_no'"))
                .as("uk_member_submit_request_no 必须是唯一索引且列顺序为 (member_id, submit_request_no)")
                .isEqualTo("0|member_id,submit_request_no");

        String dupSql = "INSERT INTO oms_order (member_id, order_sn, receiver_name, receiver_phone, submit_request_no)"
                + " VALUES (" + MEMBER_ID + ", '202612159997011001', 'it', '13900000000', '" + key + "')";
        assertThatThrownBy(() -> MallMysqlContainer.update(dupSql))
                .as("同会员同请求号的第二行必须被唯一索引拒绝")
                .isInstanceOf(IllegalStateException.class)
                .hasRootCauseInstanceOf(SQLIntegrityConstraintViolationException.class);
        assertThat(queryScalar("SELECT COUNT(*) FROM oms_order WHERE member_id=" + MEMBER_ID
                + " AND submit_request_no='" + key + "'"))
                .as("被拒那行没有落库").isEqualTo("1");

        // 阳性对照：换一个请求号，同样的插入语句能成功（不是把这一列写死/把插入拦死了）
        String otherKey = "it-p4-4-uk-0002";
        MallMysqlContainer.update("INSERT INTO oms_order (member_id, order_sn, receiver_name, receiver_phone, submit_request_no)"
                + " VALUES (" + MEMBER_ID + ", '202612159997011002', 'it', '13900000000', '" + otherKey + "')");
        assertThat(queryScalar("SELECT COUNT(*) FROM oms_order WHERE member_id=" + MEMBER_ID
                + " AND submit_request_no IN ('" + key + "','" + otherKey + "')"))
                .as("原行 + 新请求号那行 = 两行").isEqualTo("2");
    }

    @Test
    @DisplayName("R-P4-4 判据④：生成的 updateByPrimaryKeySelective 能回写 submit_request_no")
    void updateByPrimaryKeySelectivePersistsSubmitRequestNo() throws Exception {
        String token = token();
        MvcResult placed = generateOrder(token, body(newCart(), null, null), "it-p4-4-upd-0001");
        assertThat(codeOf(placed)).as("下单失败，响应=%s", placed.getResponse().getContentAsString()).isEqualTo("200");
        long id = orderIdOf(placed);

        OmsOrder patch = new OmsOrder();
        patch.setId(id);
        patch.setSubmitRequestNo("it-p4-4-upd-0002");
        assertThat(orderMapper.updateByPrimaryKeySelective(patch)).isEqualTo(1);
        assertThat(queryScalar("SELECT submit_request_no FROM oms_order WHERE id=" + id))
                .as("Mapper XML 更新语句漏了 submit_request_no 时这里会读到旧值")
                .isEqualTo("it-p4-4-upd-0002");
    }

    // ===== 键清洗：这个串会直接拼进 Redis key =====
    @Test
    @DisplayName("N-7 键清洗：非法字符/过短的 idem 键被拒，且一单都不生成（脏值不进 Redis 键）")
    void dirtyIdempotencyKeyIsRejectedWithoutPlacingOrder() throws Exception {
        String token = token();
        for (String bad : new String[]{"bad key with spaces", "../etc/passwd", "短", "a".repeat(120)}) {
            MvcResult r = generateOrder(token, body(newCart(), null, null), bad);
            assertThat(codeOf(r)).as("非法键竟然被接受：" + bad + "，响应=" + r.getResponse().getContentAsString())
                    .isEqualTo("500");
            assertThat(r.getResponse().getContentAsString()).contains("幂等键不合法");
        }
        assertThat(orderCount()).as("🔴 校验必须排在任何写之前：脏键请求不该留下订单").isZero();
        assertThat(redis.keys(redisDatabase + ":order:idem:" + MEMBER_ID + ":*"))
                .as("也不该留下幂等键").isEmpty();
    }

    // ===== 库存守卫共用：试算与下单给出同样的失败 =====
    @Test
    @DisplayName("N-6 共用段的副作用面：库存不足时试算与下单给同一条失败（不留两套口径）")
    void insufficientStockFailsIdenticallyOnBothPaths() throws Exception {
        String token = token();
        long cart = newCart();
        // 把这枚 sku 的可用库存压成 0（改的是本测试容器自己的库，不是共享开发库，也不是禁止改动的 98/102 两行）
        String originalStock = queryScalar("SELECT CAST(stock AS CHAR) FROM pms_sku_stock WHERE id=" + SKU_ID);
        String json = body(cart, null, null);
        try {
            MallMysqlContainer.update("UPDATE pms_sku_stock SET stock = lock_stock WHERE id=" + SKU_ID);
            String preview = calcAmount(token, json).getResponse().getContentAsString();
            String placed = generateOrder(token, json, "it-p1-stock-0001").getResponse().getContentAsString();
            assertThat(preview).as("试算没给出库存失败").contains("库存不足");
            assertThat(placed).as("两条路径的口径不一致 = 共用段被绕开了").contains("库存不足");
        } finally {
            // MySQL 容器是跨测试类共用的单例：不还原这一行，后面每条用例都会撞"库存不足"而失败
            MallMysqlContainer.update("UPDATE pms_sku_stock SET stock = " + originalStock + " WHERE id=" + SKU_ID);
        }
    }

    // ===== 车里有不可买的行（已下架商品）：试算与下单同一句话拒，且一行都不写 =====
    @Test
    @DisplayName("P-31 判据：已下架商品进不了下单链路（试算与下单同口径、拒后 oms_order 零新增、正常行不受影响）")
    void offShelfProductCannotBeOrdered() throws Exception {
        String token = token();
        // 自铺一枚"已下架"的商品（publish_status=0、delete_status=0）+ 一条 sku；商品行列值从种子商品 SELECT 出来，不手抄
        MallMysqlContainer.update(
                "INSERT INTO pms_product (id, name, product_sn, sub_title, price, stock, promotion_type, publish_status,"
                        + " delete_status, product_category_id, brand_id, brand_name)"
                        + " SELECT " + OFFSHELF_PRODUCT_ID + ", 'IT-P31-offshelf', 'IT-P31-SN', 'it', price, stock, 0, 0, 0,"
                        + " product_category_id, brand_id, brand_name FROM pms_product WHERE id = " + PRODUCT_ID,
                "INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock)"
                        + " VALUES (" + OFFSHELF_SKU_ID + ", " + OFFSHELF_PRODUCT_ID + ", 'IT-P31-SKU', 9.90, 10, 0)");
        assertThat(queryScalar("SELECT CAST(publish_status AS CHAR) FROM pms_product WHERE id=" + OFFSHELF_PRODUCT_ID))
                .as("前置不成立就别谈判据：这枚商品必须是下架态").isEqualTo("0");

        long offCart = newCartFor(OFFSHELF_SKU_ID);
        long goodCart = newCart();
        int before = orderCount();

        String preview = calcAmount(token, body(offCart, null, null)).getResponse().getContentAsString();
        assertThat(preview).as("试算就该拒（批35 只是标记，本批要真挡得住）").contains("商品已下架");

        String placed = generateOrder(token, body(offCart, null, null), "it-p31-offshelf").getResponse().getContentAsString();
        assertThat(placed).contains("IT-P31-offshelf").contains("商品已下架");
        assertThat(orderCount()).as("🔴 守卫排在任何写之前：拒了就不该留下订单").isEqualTo(before);
        assertThat(queryScalar("SELECT CAST(COUNT(*) AS CHAR) FROM oms_order_item WHERE product_id=" + OFFSHELF_PRODUCT_ID))
                .as("也不能留下订单项").isEqualTo("0");

        // 正向对照：同一会员的正常行照旧下得了单，证明不是守卫过宽把整条链路关掉
        String ok = generateOrder(token, body(goodCart, null, null), "it-p31-normal").getResponse().getContentAsString();
        assertThat(ok).as("阳性对照红 ⇒ 是守卫过宽，不是它生效").contains("\"code\":200");
        assertThat(orderCount()).isEqualTo(before + 1);
    }

    // ===== 订单来源 sourceType 不再写死 1（PC 单与 H5 单在库里分得开，后台「来源」下拉不再永远筛空）=====

    /** 只多一个可选键的下单体（其余字段与 body() 逐字相同，让 sourceType 成为这组用例之间唯一的变量） */
    private String bodyWithSource(long cartId, Integer sourceType) {
        return "{\"cartIds\":[" + cartId + "],\"memberReceiveAddressId\":" + ADDRESS_ID
                + ",\"payType\":0"
                + (sourceType == null ? "" : ",\"sourceType\":" + sourceType) + "}";
    }

    @Test
    @DisplayName("P-18 判据①：声明 sourceType=0 ⇒ 库里那一列是 0，且 orderSn 第 9~10 位（平台位）跟着成 00")
    void pcOrderStoresSourceTypeZeroAndSnPlatformDigitFollows() throws Exception {
        String token = token();
        long cart = newCart();
        MvcResult placed = generateOrder(token, bodyWithSource(cart, 0), "it-p18-pc-0001");
        assertThat(codeOf(placed)).as("下单失败，响应=%s", placed.getResponse().getContentAsString()).isEqualTo("200");
        long id = orderIdOf(placed);
        assertThat(queryScalar("SELECT source_type FROM oms_order WHERE id=" + id))
                .as("🔴 库里仍是 1 = 这一列还是写死的，改前正是如此").isEqualTo("0");
        String sn = jsonField(placed, "orderSn");
        assertThat(sn).as("回执里没有 orderSn").isNotNull();
        assertThat(sn).as("编号形状：8 位日期 + 2 位来源 + 2 位支付 + ≥6 位自增").hasSizeGreaterThanOrEqualTo(18);
        assertThat(sn.substring(8, 10)).as("平台位取自 source_type（generateOrderSn 的那两个 %02d）").isEqualTo("00");
    }

    @Test
    @DisplayName("P-18 判据②：不传 sourceType ⇒ 仍是 1（H5 与没改的调用方逐字不变），平台位 01")
    void absentSourceTypeKeepsLegacyAppValue() throws Exception {
        String token = token();
        long cart = newCart();
        MvcResult placed = generateOrder(token, bodyWithSource(cart, null), "it-p18-legacy-001");
        assertThat(codeOf(placed)).as("不传必须照样下得了单，响应=%s", placed.getResponse().getContentAsString()).isEqualTo("200");
        long id = orderIdOf(placed);
        assertThat(queryScalar("SELECT source_type FROM oms_order WHERE id=" + id))
                .as("🔴 这条是兼容性的阳性对照：默认值一动，H5 的单就换档了").isEqualTo("1");
        assertThat(jsonField(placed, "orderSn").substring(8, 10)).isEqualTo("01");
    }

    @Test
    @DisplayName("P-18 判据③：sourceType 传 7 ⇒ 拒并给可读文案，且 oms_order 零新增（不悄悄归成某一档）")
    void unknownSourceTypeIsRejectedRatherThanCoerced() throws Exception {
        String token = token();
        long cart = newCart();
        int before = orderCount();
        MvcResult r = generateOrder(token, bodyWithSource(cart, 7), "it-p18-bad-0001");
        assertThat(codeOf(r)).as("脏值要拒，响应=%s", r.getResponse().getContentAsString()).isNotEqualTo("200");
        assertThat(r.getResponse().getContentAsString())
                .as("文案要能看出是来源这一项错了").contains("订单来源只能是 0（PC）或 1（app）");
        assertThat(orderCount()).as("🔴 拒了就不该留下订单（守卫排在任何写之前）").isEqualTo(before);
    }

    // ===== 支付成功入账积分/成长值 =====

    /** 裸 JDBC 读会员两列（不走 /sso/info：那一路是从 Redis 整份实体读的，会读到缓存旧值） */
    private String memberIntegration() throws Exception {
        return queryScalar("SELECT CAST(integration AS CHAR) FROM ums_member WHERE id=" + MEMBER_ID);
    }

    /**
     * 夹具：把 SKU 163 所属商品的「赠送成长值 / 赠送积分」抬到非 0。
     * 不抬的话断言恒成立：种子 pms_product 这两列为 0/0，下单后 oms_order.integration = 0，
     * 入账加 0 等于没变，测试永远通过。复位在 {@link #removeAll()}。
     */
    private void makeOrderEarnable() {
        MallMysqlContainer.update("UPDATE pms_product SET gift_growth = 3, gift_point = 7 WHERE id = " + PRODUCT_ID);
    }

    private String memberGrowth() throws Exception {
        return queryScalar("SELECT CAST(growth AS CHAR) FROM ums_member WHERE id=" + MEMBER_ID);
    }

    private MvcResult paySuccess(String token, long orderId) throws Exception {
        return mockMvc.perform(post("/order/paySuccess").header("Authorization", "Bearer " + token)
                .param("orderId", String.valueOf(orderId)).param("payType", "0")).andReturn();
    }

    /** 下单并把回执里的 orderId 拿出来；返回 {orderId} */
    private long placeOneOrder(String token) throws Exception {
        long cart = newCart();
        MvcResult placed = generateOrder(token, body(cart, null, null), UUID.randomUUID().toString());
        assertThat(codeOf(placed)).as("下单失败，响应=%s", placed.getResponse().getContentAsString()).isEqualTo("200");
        return orderIdOf(placed);
    }

    @Test
    @DisplayName("P-23 ①：支付成功 ⇒ ums_member 两列各按本单可得值增加（逐值比；⛔ 不是断「变大了」）")
    void paymentSuccessCreditsEarnedIntegrationAndGrowth() throws Exception {
        String token = token();
        makeOrderEarnable();
        long orderId = placeOneOrder(token);
        String earnedIntegration = queryScalar("SELECT CAST(integration AS CHAR) FROM oms_order WHERE id=" + orderId);
        String earnedGrowth = queryScalar("SELECT CAST(growth AS CHAR) FROM oms_order WHERE id=" + orderId);
        // 前置：本单确实有可赚的量（否则断言恒成立 —— 加 0 也是"没变"）
        assertThat(Integer.parseInt(earnedIntegration)).as("夹具没铺出可赚的积分 ⇒ 判据恒真").isGreaterThan(0);
        assertThat(Integer.parseInt(earnedGrowth)).as("夹具没铺出可赚的成长值 ⇒ 判据恒真").isGreaterThan(0);
        assertThat(memberIntegration()).as("未支付前不该动").isEqualTo("1000");
        assertThat(memberGrowth()).as("未支付前不该动").isEqualTo("0");

        assertThat(codeOf(paySuccess(token, orderId))).as("模拟支付失败").isEqualTo("200");

        assertThat(memberIntegration()).isEqualTo(String.valueOf(1000 + Integer.parseInt(earnedIntegration)));
        assertThat(memberGrowth()).isEqualTo(earnedGrowth);
    }

    @Test
    @DisplayName("P-23 ②：连调两次 paySuccess ⇒ 只入一次账（阳性对照：第一次确实加了）")
    void repeatedPaymentCreditsEarnedAmountOnlyOnce() throws Exception {
        String token = token();
        makeOrderEarnable();
        long orderId = placeOneOrder(token);
        String earnedIntegration = queryScalar("SELECT CAST(integration AS CHAR) FROM oms_order WHERE id=" + orderId);

        assertThat(codeOf(paySuccess(token, orderId))).as("第一次支付").isEqualTo("200");
        String afterFirstIntegration = memberIntegration();
        String afterFirstGrowth = memberGrowth();
        // 正向校验：第一次必须真的加了，否则下面"第二次没变"恒成立
        assertThat(afterFirstIntegration).isEqualTo(String.valueOf(1000 + Integer.parseInt(earnedIntegration)));
        assertThat(Integer.parseInt(afterFirstGrowth)).isGreaterThan(0);

        assertThat(codeOf(paySuccess(token, orderId))).as("重复回调仍回 200（幂等闸门回 0 行）").isEqualTo("200");

        assertThat(memberIntegration()).as("⚡幂等：第二次不许再加").isEqualTo(afterFirstIntegration);
        assertThat(memberGrowth()).as("⚡幂等：第二次不许再加").isEqualTo(afterFirstGrowth);
    }

    @Test
    @DisplayName("P-23 ③：下单后不支付 ⇒ 两列一分不动（入账时点是支付成功，不是下单）")
    void unpaidOrderCreditsNothing() throws Exception {
        String token = token();
        makeOrderEarnable();
        placeOneOrder(token);
        assertThat(memberIntegration()).isEqualTo("1000");
        assertThat(memberGrowth()).isEqualTo("0");
    }

    // ===== 挣分 → 花分 的完整链路（支付入账那三条只证了前半段） =====

    /**
     * 这条要证的不是"积分能不能花"（夹具预置的 1000 分本来就能抵 2 元、取消能退回），
     * 而是<b>通过产品路径（支付）挣到的分，下一单当场就花得掉</b>。
     *
     * <p>为什么必须单独一条：{@code @BeforeEach} 给会员预置了 1000 分，在那种夹具下"能抵扣"
     * 永远证明不了分从哪来；只有把余额清到 0、让积分只能来自本链第一单，这条链才算被证完。
     *
     * <p>排除了外部来源之后，余额只可能是本链第一单挣的：<b>0 → +earned → −earned = 0</b>。
     */
    @Test
    @DisplayName("G-9：会员积分从 0 起 ⇒ 支付挣到的分能被下一单真抵掉钱（⛔ 不靠夹具塞分）")
    void integrationEarnedByPaymentIsSpendableOnTheNextOrder() throws Exception {
        // 会员是「缓存读优先」（getCurrentMember 命中缓存就不回库）⇒ 起手清一次，别读到上一条用例的旧实体
        memberCacheService.delMember(MEMBER_ID);
        String token = token();
        MallMysqlContainer.update("UPDATE ums_member SET integration = 0 WHERE id = " + MEMBER_ID);
        memberCacheService.delMember(MEMBER_ID);
        assertThat(memberIntegration()).as("前置：起手必须 0 分（否则抵扣成立证明不了分从哪来）").isEqualTo("0");

        // 第一单：不带抵扣 → 支付 → 挣分。gift_point 抬到 200（不低于最小使用单位 100，
        // 与「200 分抵 2.00 元」同档，落在 50% 单笔上限内）；复位在 removeAll()
        MallMysqlContainer.update("UPDATE pms_product SET gift_growth = 3, gift_point = 200 WHERE id = " + PRODUCT_ID);
        long earnOrderId = placeOneOrder(token);
        String earned = queryScalar("SELECT CAST(integration AS CHAR) FROM oms_order WHERE id=" + earnOrderId);
        assertThat(Integer.parseInt(earned)).as("前置：这一单没挣到可抵扣的量 ⇒ 下面的判据恒真").isGreaterThanOrEqualTo(100);
        assertThat(codeOf(paySuccess(token, earnOrderId))).as("模拟支付失败").isEqualTo("200");
        // 正向校验：挣的分确实进了会员账（支付入账链路在这里必须是通的，否则下面的"能花"无从谈起）
        assertThat(memberIntegration()).as("支付入账没发生（P-23 那条链断了）").isEqualTo(earned);

        // 第二单：把**同一批分**花掉
        long cart = newCart();
        MvcResult spent = generateOrder(token, body(cart, null, Integer.parseInt(earned)),
                java.util.UUID.randomUUID().toString());
        assertThat(codeOf(spent)).as("次单下单被拒 ⇒「支付完就能用积分抵扣下一单」这条链今天仍不成立，响应=%s",
                spent.getResponse().getContentAsString()).isEqualTo("200");
        long spentOrderId = orderIdOf(spent);

        assertThat(queryScalar("SELECT CAST(use_integration AS CHAR) FROM oms_order WHERE id=" + spentOrderId))
                .as("次单用的积分必须 = 第一单挣的那笔").isEqualTo(earned);
        assertThat(new java.math.BigDecimal(queryScalar(
                "SELECT CAST(integration_amount AS CHAR) FROM oms_order WHERE id=" + spentOrderId)))
                .as("100 分 = 1 元 ⇒ 抵掉的必须是真钱").isEqualByComparingTo(
                new java.math.BigDecimal(earned).divide(new java.math.BigDecimal("100"), 2, java.math.RoundingMode.HALF_EVEN));
        assertThat(new java.math.BigDecimal(payAmountOfOrder(spentOrderId)))
                .as("抵扣必须落到应付金额上（应付 < 商品合计）").isLessThan(
                new java.math.BigDecimal(queryScalar("SELECT CAST(total_amount AS CHAR) FROM oms_order WHERE id=" + spentOrderId)));
        // 归零是这条测试的收尾断言：起点 0、挣 earned、花 earned，余额只能回到 0，中间没有任何外部注分
        assertThat(memberIntegration()).as("花完必须归 0（分全程来自第一单）").isEqualTo("0");
    }

    // ===== 下单用掉的积分必须落库 + 取消订单后退分 =====

    @Test
    @DisplayName("批A-P0：下单用积分 ⇒ oms_order.use_integration 必须落库（改前恒 NULL）；会员取消后按原额退回")
    void usedIntegrationIsPersistedAndRefundedOnCancel() throws Exception {
        // 防夹具串味：当前会员是「缓存读优先」（getCurrentMember 命中缓存就不回库），
        // 别的用例 paySuccess 入账后可能把旧实体重新缓存进来，不清它这条会读到 1007 而不是本用例的 1000
        memberCacheService.delMember(MEMBER_ID);
        String token = token();
        long cart = newCart();
        // 200 积分 = 2 元（种子规则 100 积分/1 元、单笔上限 50%，与金额契约那条用例同款夹具）
        String json = body(cart, null, 200);

        MvcResult placed = generateOrder(token, json, "it-bA-integration-01");
        assertThat(codeOf(placed)).as("下单失败，响应=%s", placed.getResponse().getContentAsString()).isEqualTo("200");
        long orderId = orderIdOf(placed);

        // 前置校验：分真的被扣了（1000 → 800），否则"退回"无从谈起
        assertThat(memberIntegration()).as("前置：下单必须真扣分").isEqualTo("800");
        // 核心断言：订单行必须记住用了多少积分（修复前这一格恒 NULL，取消/超时的退分分支永远不会执行）
        assertThat(queryScalar("SELECT CAST(use_integration AS CHAR) FROM oms_order WHERE id=" + orderId))
                .as("🔴 改前 use_integration 恒 NULL（setter 排在 insert 之后，只改内存）：取消/超时退分分支恒不生效")
                .isEqualTo("200");

        // 会员取消（/order/cancelUserOrder ⇒ cancelOrder(orderId, memberId) 那条：退库存 + 退券 + 退积分）
        MvcResult cancelled = mockMvc.perform(post("/order/cancelUserOrder").header("Authorization", "Bearer " + token)
                .param("orderId", String.valueOf(orderId))).andReturn();
        assertThat(codeOf(cancelled)).as("取消失败，响应=%s", cancelled.getResponse().getContentAsString()).isEqualTo("200");
        assertThat(queryScalar("SELECT CAST(status AS CHAR) FROM oms_order WHERE id=" + orderId)).isEqualTo("4");
        // 退回后：800 → 1000
        assertThat(memberIntegration()).as("取消后积分必须回到原额（改前这条恒不成立：退分分支根本没进）").isEqualTo("1000");
    }

    @Test
    @DisplayName("批A-P1：收货地址不存在/不属于本人 ⇒ HTTP 200 + 业务失败（改前 NPE 裸 500）")
    void unknownAddressIsRejectedGracefullyNot500() throws Exception {
        String token = token();
        long cart = newCart();
        String json = "{\"cartIds\":[" + cart + "],\"memberReceiveAddressId\":998899,\"payType\":0}";

        MvcResult r = generateOrder(token, json, null);

        assertThat(r.getResponse().getStatus())
                .as("改前这里是 NPE 裸抛（等价 HTTP 500 白标体）；改后必须落在同一层业务失败壳里")
                .isEqualTo(200);
        assertThat(codeOf(r)).as("失败码走既有 Asserts.fail 口径（code 500），不是白标 500").isEqualTo("500");
        assertThat(r.getResponse().getContentAsString()).contains("收货地址不存在");
    }

    // ===== 买家留言（note）落库：用本类的真下单夹具（product 36 / sku 163）+ 裸 JDBC 回读验证 =====

    /** 把一段 Java 字符串转成 JSON 字面量（只转义反斜杠与双引号，够本类用） */
    private static String jsonString(String raw) {
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** 带买家留言的下单体（券/积分都不带，与既有夹具同款，只多一个 note 键） */
    private String bodyWithNote(long cartId, String noteJsonLiteral) {
        return "{\"cartIds\":[" + cartId + "],\"memberReceiveAddressId\":" + ADDRESS_ID
                + ",\"payType\":0,\"note\":" + noteJsonLiteral + "}";
    }

    /** 订单行上的买家留言（裸 JDBC 回读，NULL 原样回 null） */
    private String noteOfOrder(long orderId) throws Exception {
        return queryScalar("SELECT note FROM oms_order WHERE id=" + orderId);
    }

    @Test
    @DisplayName("N-5 判据①：带留言下单 ⇒ oms_order.note 落库且是 trim 后的值（改前那行 setNote 不存在 ⇒ 恒 null）")
    void buyerNoteIsPersistedTrimmedOnTheOrderRow() throws Exception {
        String token = token();
        long cart = newCart();
        // 首尾故意带空白：既证「落库了」，也证「落的是 trim 后的值」
        String json = bodyWithNote(cart, jsonString("  IT 留言：请在工作日送达  "));

        MvcResult placed = generateOrder(token, json, null);
        assertThat(codeOf(placed)).as("下单失败，响应=%s", placed.getResponse().getContentAsString()).isEqualTo("200");
        long orderId = orderIdOf(placed);
        // 前置校验：这一单真落库了（orderSn 能反查到 id）——否则「note 读到 null」与
        //「订单压根没建」在断言上无法区分
        assertThat(queryScalar("SELECT CAST(pay_amount AS CHAR) FROM oms_order WHERE id=" + orderId))
                .as("前置：订单行必须真在库里").isNotNull();

        assertThat(noteOfOrder(orderId))
                .as("🔴 `OmsPortalOrderServiceImpl:148` 那行 setNote 被摘掉时这里必须红（变异 M1）")
                .isEqualTo("IT 留言：请在工作日送达");
    }

    @Test
    @DisplayName("N-5 判据②：不传 note（H5 现状形状）与只传空白 ⇒ 列都是 NULL，且同上下文阳性对照必须落库")
    void absentOrBlankBuyerNoteStaysNull() throws Exception {
        String token = token();
        // ① 不传 note 键：与 H5 现在的下单体逐字相同的形状（兼容性那一格）
        long cart1 = newCart();
        MvcResult r1 = generateOrder(token, body(cart1, null, null), null);
        assertThat(codeOf(r1)).as("下单失败，响应=%s", r1.getResponse().getContentAsString()).isEqualTo("200");
        long id1 = orderIdOf(r1);
        // ② 只传空白：必须归一成 NULL，而不是把空白/空串写进列
        long cart2 = newCart();
        MvcResult r2 = generateOrder(token, bodyWithNote(cart2, jsonString("   ")), null);
        assertThat(codeOf(r2)).as("下单失败，响应=%s", r2.getResponse().getContentAsString()).isEqualTo("200");
        long id2 = orderIdOf(r2);
        // ③ 正向对照：同一方法、同一上下文里带内容的留言必须落库，证明写入链路本身是通的
        //    （没有这一条，「读到 NULL」既可能是归一成 NULL、也可能是整条链路没写）
        long cart3 = newCart();
        MvcResult r3 = generateOrder(token, bodyWithNote(cart3, jsonString("对照")), null);
        assertThat(codeOf(r3)).as("下单失败，响应=%s", r3.getResponse().getContentAsString()).isEqualTo("200");
        long id3 = orderIdOf(r3);
        assertThat(noteOfOrder(id3)).as("阳性对照：带内容的留言在同一上下文里确实落库").isEqualTo("对照");

        // `IS NULL` 直接问库（不是拿空串当没写：'' 与 NULL 在这一列是两回事）
        assertThat(queryScalar("SELECT note IS NULL FROM oms_order WHERE id=" + id1))
                .as("不传 note ⇒ 列必须是 NULL").isEqualTo("1");
        assertThat(queryScalar("SELECT note IS NULL FROM oms_order WHERE id=" + id2))
                .as("🔴 纯空白必须归一成 NULL（`trimmed.isEmpty() ? null : trimmed` 那个三元被改成只留 trimmed 时这里必须红，变异 M2）")
                .isEqualTo("1");
    }

    @Test
    @DisplayName("N-5 判据③：501 字被明确拒且零新增；500 字（列宽边界）放行并逐字落库")
    void overlongBuyerNoteIsRejectedAtTheColumnBoundary() throws Exception {
        String token = token();
        // ① 501 字：必须是可读的业务失败，不是 MySQL 1406 冒成的一条白标 500
        long cart1 = newCart();
        MvcResult rejected = generateOrder(token, bodyWithNote(cart1, jsonString("a".repeat(501))), null);
        assertThat(rejected.getResponse().getStatus()).as("业务失败也要落在 HTTP 200 的壳里").isEqualTo(200);
        assertThat(codeOf(rejected)).as("超长留言走 Asserts.fail（code 500 + 中文文案），不是 1406").isEqualTo("500");
        assertThat(rejected.getResponse().getContentAsString()).contains("给商家留言不能超过 500 字");
        assertThat(orderCount()).as("被拒的请求不许留下任何订单行").isEqualTo(0);

        // ② 正向对照 = 边界的另一侧：正好 500 字必须放行（没有这一条，守卫写成 `> 0` 也能全过；
        //    上界误写成 `> 501` 时这条会失败）
        String exact = "b".repeat(500);
        long cart2 = newCart();
        MvcResult ok = generateOrder(token, bodyWithNote(cart2, jsonString(exact)), null);
        assertThat(codeOf(ok)).as("500 字是 varchar(500) 的边界，必须放行，响应=%s",
                ok.getResponse().getContentAsString()).isEqualTo("200");
        long okId = orderIdOf(ok);
        assertThat(queryScalar("SELECT CHAR_LENGTH(note) FROM oms_order WHERE id=" + okId))
                .as("落库长度必须正好 500（既证明放行的是边界值、也证明没被截断）").isEqualTo("500");
        assertThat(noteOfOrder(okId)).isEqualTo(exact);
    }
}
