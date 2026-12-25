package com.dev.mall.portal.it;

import cn.hutool.crypto.digest.BCrypt;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.dev.mall.portal.order.service.OmsPortalOrderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B-MT4 下单拆单与子单履约的端到端判据（真 MySQL + Redis + RabbitMQ）：
 * 三店混购 1 父 + 3 子六项守恒、幂等、子单插入失败整笔回滚、支付/取消/超时父子联动、
 * 按子单确认收货（部分不完成、全部才完成、他人子单拒绝）、自动确认收货售后阻断只跳该子单、存量兼容。
 *
 * <p>夹具号段 993_1xx~993_9xx；每使用例清理本会员订单/子单/明细/购物车/券与自铺商品/商家。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-mt4-placeholder-not-a-secret",
        "mall.order.dev-endpoints.enabled=true",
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
class OrderSplitLifecycleIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-mt4-" + UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long MEMBER_ID = 993_811L;
    private static final long OTHER_MEMBER_ID = 993_812L;
    private static final String USERNAME = "it_mt4_user";
    private static final String OTHER_USERNAME = "it_mt4_other";
    private static final String PASSWORD = "it-mt4-" + Long.toHexString(System.nanoTime());
    private static final String OTHER_PASSWORD = "it-mt4-o-" + Long.toHexString(System.nanoTime());
    private static final long ADDRESS_ID = 993_821L;

    private static final long MERCHANT_A = 993_111L;
    private static final long MERCHANT_B = 993_112L;
    private static final long MERCHANT_C = 993_113L;
    private static final long MERCHANT_D = 993_114L;
    private static final long PRODUCT_A = 993_311L;
    private static final long PRODUCT_B = 993_312L;
    private static final long PRODUCT_C = 993_313L;
    private static final long PRODUCT_D = 993_314L;
    private static final long SKU_A = 993_411L;
    private static final long SKU_B = 993_412L;
    private static final long SKU_C = 993_413L;
    private static final long SKU_D = 993_414L;
    private static final long COUPON_ID = 993_911L;

    private static final long DIRECT_PARENT = 993_511L;
    private static final long DIRECT_SUB_A = 993_611L;
    private static final long DIRECT_SUB_B = 993_612L;
    private static final long DIRECT_SUB_C = 993_613L;
    private static final long DIRECT_ITEM_A = 993_711L;
    private static final long DIRECT_ITEM_B = 993_712L;
    private static final long DIRECT_ITEM_C = 993_713L;
    private static final long RETURN_APPLY_ID = 993_951L;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private OmsPortalOrderService portalOrderService;
    @Autowired
    private StringRedisTemplate redis;
    @Value("${redis.database}")
    private String redisDatabase;
    private final List<String> idemKeys = new ArrayList<>();

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void seed() throws Exception {
        clean();
        MallMysqlContainer.update(
                "INSERT INTO ums_member (id, username, password, nickname, phone, status, member_level_id, growth, integration, create_time)"
                        + " VALUES (" + MEMBER_ID + ", '" + USERNAME + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                        + "', '" + USERNAME + "', '199000993811', 1, 1, 0, 1000, NOW()),"
                        + "(" + OTHER_MEMBER_ID + ", '" + OTHER_USERNAME + "', '" + BCrypt.hashpw(OTHER_PASSWORD, BCrypt.gensalt())
                        + "', '" + OTHER_USERNAME + "', '199000993812', 1, 1, 0, 0, NOW())",
                "INSERT INTO ums_member_receive_address (id, member_id, name, phone_number, default_status, province,"
                        + " city, region, detail_address, post_code) VALUES (" + ADDRESS_ID + ", " + MEMBER_ID
                        + ", 'IT 收件人', '199000993811', 1, '北京', '北京市', '朝阳区', 'IT 路 4 号', '100000')",
                "INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES "
                        + "(" + MERCHANT_A + ", 'IT-MT4-A', 'IT-MT4 甲店', 1, NOW(), NOW()),"
                        + "(" + MERCHANT_B + ", 'IT-MT4-B', 'IT-MT4 乙店', 1, NOW(), NOW()),"
                        + "(" + MERCHANT_C + ", 'IT-MT4-C', 'IT-MT4 丙店', 1, NOW(), NOW()),"
                        + "(" + MERCHANT_D + ", 'IT-MT4-D', 'IT-MT4 丁店', 1, NOW(), NOW())",
                "INSERT INTO pms_product (id, product_sn, name, price, publish_status, delete_status, sale, stock,"
                        + " sort, product_attribute_category_id, product_category_id, merchant_id, promotion_type,"
                        + " brand_name, sub_title, gift_growth, gift_point) VALUES "
                        + "(" + PRODUCT_A + ", 'IT-MT4-PA', 'IT-MT4 甲店商品', 100.00, 1, 0, 0, 100, 0, 1, 7, " + MERCHANT_A + ", 0, 'IT', 'it', 0, 0),"
                        + "(" + PRODUCT_B + ", 'IT-MT4-PB', 'IT-MT4 乙店商品', 100.00, 1, 0, 0, 100, 0, 1, 7, " + MERCHANT_B + ", 0, 'IT', 'it', 0, 0),"
                        + "(" + PRODUCT_C + ", 'IT-MT4-PC', 'IT-MT4 丙店商品', 200.00, 1, 0, 0, 100, 0, 1, 7, " + MERCHANT_C + ", 0, 'IT', 'it', 0, 0),"
                        + "(" + PRODUCT_D + ", 'IT-MT4-PD', 'IT-MT4 丁店商品', 50.00, 1, 0, 0, 100, 0, 1, 7, " + MERCHANT_D + ", 0, 'IT', 'it', 0, 0)",
                "INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock) VALUES "
                        + "(" + SKU_A + ", " + PRODUCT_A + ", 'IT-MT4-SA', 100.00, 10, 0),"
                        + "(" + SKU_B + ", " + PRODUCT_B + ", 'IT-MT4-SB', 100.00, 10, 0),"
                        + "(" + SKU_C + ", " + PRODUCT_C + ", 'IT-MT4-SC', 200.00, 10, 0),"
                        + "(" + SKU_D + ", " + PRODUCT_D + ", 'IT-MT4-SD', 50.00, 10, 0)",
                "INSERT INTO sms_coupon (id, type, name, platform, count, amount, per_limit, min_point,"
                        + " start_time, end_time, use_type, note, publish_count, use_count, receive_count, enable_time)"
                        + " VALUES (" + COUPON_ID + ", 0, 'IT-MT4 平台券', 0, 100, 30.00, 1, 0.00,"
                        + " NOW() - INTERVAL 30 DAY, NOW() + INTERVAL 30 DAY, 0, 'it-mt4', 100, 0, 0, NOW())",
                "INSERT INTO sms_coupon_history (coupon_id, member_id, coupon_code, member_nickname, get_type,"
                        + " create_time, use_status) VALUES (" + COUPON_ID + ", " + MEMBER_ID + ", 'ITMT4', 'it_mt4', 1, NOW(), 0)");
    }

    @AfterEach
    void cleanAll() throws Exception {
        for (String key : idemKeys) {
            redis.delete(redisDatabase + ":order:idem:" + MEMBER_ID + ":" + key);
        }
        idemKeys.clear();
        clean();
    }

    private void clean() throws Exception {
        MallMysqlContainer.update(
                "DROP TRIGGER IF EXISTS it_mt4_fail_sub",
                "DELETE FROM oms_order_return_apply WHERE order_id IN (SELECT id FROM oms_order WHERE member_id IN (" + MEMBER_ID + "," + OTHER_MEMBER_ID + "))",
                "DELETE FROM oms_sub_order WHERE parent_order_id IN (SELECT id FROM oms_order WHERE member_id IN (" + MEMBER_ID + "," + OTHER_MEMBER_ID + "))",
                "DELETE FROM oms_order_item WHERE order_id IN (SELECT id FROM oms_order WHERE member_id IN (" + MEMBER_ID + "," + OTHER_MEMBER_ID + "))",
                "DELETE FROM oms_order WHERE member_id IN (" + MEMBER_ID + "," + OTHER_MEMBER_ID + ")",
                "DELETE FROM oms_cart_item WHERE member_id IN (" + MEMBER_ID + "," + OTHER_MEMBER_ID + ")",
                "DELETE FROM ums_member_receive_address WHERE member_id IN (" + MEMBER_ID + "," + OTHER_MEMBER_ID + ")",
                "DELETE FROM ums_member WHERE id IN (" + MEMBER_ID + "," + OTHER_MEMBER_ID + ")",
                "DELETE FROM sms_coupon_history WHERE member_id = " + MEMBER_ID,
                "DELETE FROM sms_coupon WHERE id = " + COUPON_ID,
                "DELETE FROM pms_sku_stock WHERE id IN (" + SKU_A + "," + SKU_B + "," + SKU_C + "," + SKU_D + ")",
                "DELETE FROM pms_product WHERE id IN (" + PRODUCT_A + "," + PRODUCT_B + "," + PRODUCT_C + "," + PRODUCT_D + ")",
                "DELETE FROM ums_merchant WHERE id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + "," + MERCHANT_D + ")");
    }

    private String login(String username, String password) throws Exception {
        String out = mockMvc.perform(post("/sso/login").param("username", username).param("password", password))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(out);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", out).isTrue();
        return m.group(1);
    }

    private long addCart(String token, long productId, long skuId, int quantity) throws Exception {
        String json = "{\"productId\":" + productId + ",\"productSkuId\":" + skuId + ",\"quantity\":" + quantity + "}";
        MvcResult result = mockMvc.perform(post("/cart/add").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json)).andReturn();
        JsonNode root = json200(result);
        return root.path("data").path("cartId").asLong();
    }

    private JsonNode json200(MvcResult result) throws Exception {
        String raw = body(result);
        assertThat(result.getResponse().getStatus()).as("HTTP 状态不是 200，响应=%s", raw).isEqualTo(200);
        JsonNode root = JSON.readTree(raw);
        assertThat(root.path("code").asInt()).as("响应 code 不是 200，响应=%s", raw).isEqualTo(200);
        return root;
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    private String threeStoreBody(String cartIds) {
        return "{\"cartIds\":" + cartIds + ",\"memberReceiveAddressId\":" + ADDRESS_ID
                + ",\"couponId\":" + COUPON_ID + ",\"useIntegration\":500,\"payType\":0}";
    }

    private String threeStoreCarts(String token) throws Exception {
        long a = addCart(token, PRODUCT_A, SKU_A, 1);
        long b = addCart(token, PRODUCT_B, SKU_B, 2);
        long c = addCart(token, PRODUCT_C, SKU_C, 1);
        return "[" + a + "," + b + "," + c + "]";
    }

    private MvcResult place(String token, String json, String idemKey) throws Exception {
        var builder = post("/order/generateOrder").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json);
        if (idemKey != null) {
            if (!idemKeys.contains(idemKey)) {
                idemKeys.add(idemKey);
            }
            builder = builder.header("X-Mall-Order-Idem", idemKey);
        }
        return mockMvc.perform(builder).andReturn();
    }

    private long placeThreeStoreOrder(String token) throws Exception {
        MvcResult result = place(token, threeStoreBody(threeStoreCarts(token)), null);
        JsonNode root = json200(result);
        long orderId = root.path("data").path("order").path("id").asLong();
        assertThat(orderId).as("下单响应缺 order.id，响应=%s", body(result)).isPositive();
        return orderId;
    }

    private JsonNode orderSubOrders(long orderId) throws Exception {
        return JSON.readTree(JSON.writeValueAsString(queryRows(
                "SELECT id, merchant_id, status, total_amount, freight_amount, promotion_amount, coupon_amount,"
                        + " integration_amount, pay_amount, discount_amount, refund_status, legacy, sub_order_sn,"
                        + " receiver_name, auto_confirm_day, delivery_company, delivery_sn,"
                        + " DATE_FORMAT(delivery_time,'%Y-%m-%d %H:%i:%s') delivery_time,"
                        + " DATE_FORMAT(receive_time,'%Y-%m-%d %H:%i:%s') receive_time"
                        + " FROM oms_sub_order WHERE parent_order_id=" + orderId + " ORDER BY merchant_id")));
    }

    private static List<java.util.Map<String, Object>> queryRows(String sql) throws Exception {
        List<java.util.Map<String, Object>> rows = new ArrayList<>();
        try (Connection c = MallMysqlContainer.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            int cols = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
                for (int i = 1; i <= cols; i++) {
                    row.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                }
                rows.add(row);
            }
        }
        return rows;
    }

    private static java.math.BigDecimal dec(Object value) {
        return new java.math.BigDecimal(String.valueOf(value));
    }

    private static String scalar(String sql) throws Exception {
        try (Connection c = MallMysqlContainer.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static long scalarLong(String sql) throws Exception {
        String value = scalar(sql);
        return value == null ? 0L : Long.parseLong(value);
    }

    @Test
    @DisplayName("三店混购 → 1 父单 + 3 子单，六项金额逐分守恒；明细回填 sub_order_id；库存只锁一次")
    void threeStoreOrderSplitsAndConservesSixAmounts() throws Exception {
        String token = login(USERNAME, PASSWORD);
        MvcResult result = place(token, threeStoreBody(threeStoreCarts(token)), null);
        JsonNode root = json200(result);
        JsonNode data = root.path("data");
        long orderId = data.path("order").path("id").asLong();
        assertThat(orderId).isPositive();
        assertThat(data.path("subOrderList").isArray()).as("下单响应应返回 subOrderList").isTrue();
        assertThat(data.path("subOrderList").size()).isEqualTo(3);

        java.util.Map<String, Object> parent = queryRows(
                "SELECT order_sn, total_amount, freight_amount, promotion_amount, coupon_amount, integration_amount,"
                        + " pay_amount, discount_amount, status, confirm_status FROM oms_order WHERE id=" + orderId).get(0);
        String orderSn = String.valueOf(parent.get("order_sn"));
        assertThat(dec(parent.get("total_amount"))).isEqualByComparingTo("500.00");
        assertThat(dec(parent.get("freight_amount"))).isEqualByComparingTo("0.00");
        assertThat(dec(parent.get("promotion_amount"))).isEqualByComparingTo("0.00");
        assertThat(dec(parent.get("coupon_amount"))).isEqualByComparingTo("30.00");
        assertThat(dec(parent.get("integration_amount"))).isEqualByComparingTo("5.00");
        assertThat(dec(parent.get("pay_amount"))).isEqualByComparingTo("465.00");
        assertThat(dec(parent.get("discount_amount"))).isEqualByComparingTo("0.00");
        assertThat(((Number) parent.get("status")).intValue()).isZero();
        assertThat(((Number) parent.get("confirm_status")).intValue()).isZero();

        JsonNode subs = orderSubOrders(orderId);
        assertThat(subs.size()).as("三店混购必须 1 父 + 3 子").isEqualTo(3);
        String[][] expected = {
                // merchantId,total,freight,promo,coupon,integration,pay
                {String.valueOf(MERCHANT_A), "100.00", "0.00", "0.00", "6.00", "1.00", "93.00"},
                {String.valueOf(MERCHANT_B), "200.00", "0.00", "0.00", "12.00", "2.00", "186.00"},
                {String.valueOf(MERCHANT_C), "200.00", "0.00", "0.00", "12.00", "2.00", "186.00"},
        };
        java.math.BigDecimal sumTotal = java.math.BigDecimal.ZERO;
        java.math.BigDecimal sumFreight = java.math.BigDecimal.ZERO;
        java.math.BigDecimal sumPromo = java.math.BigDecimal.ZERO;
        java.math.BigDecimal sumCoupon = java.math.BigDecimal.ZERO;
        java.math.BigDecimal sumIntegration = java.math.BigDecimal.ZERO;
        java.math.BigDecimal sumPay = java.math.BigDecimal.ZERO;
        for (int i = 0; i < 3; i++) {
            JsonNode sub = subs.get(i);
            assertThat(sub.path("merchant_id").asLong()).isEqualTo(Long.parseLong(expected[i][0]));
            assertThat(dec(sub.path("total_amount").asText())).isEqualByComparingTo(expected[i][1]);
            assertThat(dec(sub.path("freight_amount").asText())).isEqualByComparingTo(expected[i][2]);
            assertThat(dec(sub.path("promotion_amount").asText())).isEqualByComparingTo(expected[i][3]);
            assertThat(dec(sub.path("coupon_amount").asText())).isEqualByComparingTo(expected[i][4]);
            assertThat(dec(sub.path("integration_amount").asText())).isEqualByComparingTo(expected[i][5]);
            assertThat(dec(sub.path("pay_amount").asText())).isEqualByComparingTo(expected[i][6]);
            assertThat(dec(sub.path("discount_amount").asText())).isEqualByComparingTo("0.00");
            assertThat(sub.path("status").asInt()).isZero();
            assertThat(sub.path("legacy").asInt()).isZero();
            assertThat(sub.path("refund_status").asInt()).isZero();
            assertThat(sub.path("sub_order_sn").asText()).startsWith(orderSn + "-");
            assertThat(sub.path("receiver_name").asText()).isEqualTo("IT 收件人");
            assertThat(sub.path("auto_confirm_day").asInt()).isPositive();
            sumTotal = sumTotal.add(dec(sub.path("total_amount").asText()));
            sumFreight = sumFreight.add(dec(sub.path("freight_amount").asText()));
            sumPromo = sumPromo.add(dec(sub.path("promotion_amount").asText()));
            sumCoupon = sumCoupon.add(dec(sub.path("coupon_amount").asText()));
            sumIntegration = sumIntegration.add(dec(sub.path("integration_amount").asText()));
            sumPay = sumPay.add(dec(sub.path("pay_amount").asText()));
        }
        assertThat(sumTotal).isEqualByComparingTo("500.00");
        assertThat(sumFreight).isEqualByComparingTo("0.00");
        assertThat(sumPromo).isEqualByComparingTo("0.00");
        assertThat(sumCoupon).isEqualByComparingTo("30.00");
        assertThat(sumIntegration).isEqualByComparingTo("5.00");
        assertThat(sumPay).isEqualByComparingTo("465.00");

        List<java.util.Map<String, Object>> items = queryRows(
                "SELECT i.product_id, i.product_quantity, i.sub_order_id, s.merchant_id, i.coupon_amount,"
                        + " i.integration_amount, i.real_amount, i.product_price"
                        + " FROM oms_order_item i JOIN oms_sub_order s ON s.id=i.sub_order_id"
                        + " WHERE i.order_id=" + orderId + " ORDER BY i.product_id");
        assertThat(items).hasSize(3);
        for (java.util.Map<String, Object> item : items) {
            assertThat(item.get("sub_order_id")).as("每条明细必须回填所属子单").isNotNull();
            assertThat(item.get("sub_order_id")).isNotNull();
        }
        java.util.Map<String, Object> itemA = items.stream().filter(r -> Long.valueOf(PRODUCT_A).equals(((Number) r.get("product_id")).longValue())).findFirst().orElseThrow();
        assertThat(itemA.get("sub_order_id")).isNotNull();
        assertThat(((Number) itemA.get("merchant_id")).longValue()).isEqualTo(MERCHANT_A);
        assertThat(dec(itemA.get("coupon_amount"))).isEqualByComparingTo("6.00");
        assertThat(dec(itemA.get("integration_amount"))).isEqualByComparingTo("1.00");
        assertThat(dec(itemA.get("real_amount"))).isEqualByComparingTo("93.00");
        java.util.Map<String, Object> itemB = items.stream().filter(r -> Long.valueOf(PRODUCT_B).equals(((Number) r.get("product_id")).longValue())).findFirst().orElseThrow();
        assertThat(((Number) itemB.get("merchant_id")).longValue()).isEqualTo(MERCHANT_B);
        assertThat(((Number) itemB.get("product_quantity")).intValue()).isEqualTo(2);
        assertThat(dec(itemB.get("coupon_amount"))).isEqualByComparingTo("6.00");
        assertThat(dec(itemB.get("integration_amount"))).isEqualByComparingTo("1.00");
        assertThat(dec(itemB.get("real_amount"))).isEqualByComparingTo("93.00");

        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_A)).isEqualTo(1L);
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_B)).isEqualTo(2L);
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_C)).isEqualTo(1L);
    }

    @Test
    @DisplayName("重复提交同幂等键 → 返回同一父单 id，不新增子单；支付一次全部子单 0→1，重复回调不二次扣库存")
    void duplicateIdempotencyAndPaymentLink() throws Exception {
        String token = login(USERNAME, PASSWORD);
        String json = threeStoreBody(threeStoreCarts(token));
        String idemKey = "it-mt4-idem-" + System.nanoTime();
        MvcResult first = place(token, json, idemKey);
        JsonNode firstRoot = json200(first);
        long orderId = firstRoot.path("data").path("order").path("id").asLong();
        assertThat(orderId).isPositive();
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_order WHERE member_id=" + MEMBER_ID)).isEqualTo(1);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_sub_order WHERE parent_order_id=" + orderId)).isEqualTo(3);

        MvcResult second = place(token, json, idemKey);
        JsonNode secondRoot = json200(second);
        assertThat(secondRoot.path("data").path("duplicated").asBoolean()).isTrue();
        assertThat(secondRoot.path("data").path("orderId").asLong()).isEqualTo(orderId);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_order WHERE member_id=" + MEMBER_ID)).isEqualTo(1);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_sub_order WHERE parent_order_id=" + orderId))
                .as("同键重复提交不得新增子单").isEqualTo(3);

        // 支付成功：全部子 0→1；库存实扣一次；重复回调 0 不二次扣
        portalOrderService.paySuccess(orderId, 1);
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + orderId)).isEqualTo(1);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_sub_order WHERE parent_order_id=" + orderId + " AND status=1")).isEqualTo(3);
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_A)).isEqualTo(9);
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_B)).isEqualTo(8);
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_C)).isEqualTo(9);
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_A)).isZero();
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_B)).isZero();
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_C)).isZero();

        Integer repeat = portalOrderService.paySuccess(orderId, 1);
        assertThat(repeat).isZero();
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_A)).isEqualTo(9);
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_B)).isEqualTo(8);
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_C)).isEqualTo(9);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_sub_order WHERE parent_order_id=" + orderId + " AND status=1")).isEqualTo(3);
    }

    @Test
    @DisplayName("强制子单插入失败 → 父单/明细/库存锁定/购物车全部回滚；移除故障后同一购物车可正常下单")
    void subOrderInsertFailureRollsBackWholeOrder() throws Exception {
        String token = login(USERNAME, PASSWORD);
        long cartD = addCart(token, PRODUCT_D, SKU_D, 1);
        String json = "{\"cartIds\":[" + cartD + "],\"memberReceiveAddressId\":" + ADDRESS_ID + ",\"payType\":0}";
        // 共享 IT 容器里其他类可能留有子单行（本类不清理别家数据）：按前后差值断言本单失败后没多出子单
        long subsBefore = scalarLong("SELECT COUNT(*) FROM oms_sub_order");

        // 故障注入：把子单表临时改名，父单插入后的子单创建必然失败 → 验证整笔回滚
        MallMysqlContainer.update("RENAME TABLE oms_sub_order TO oms_sub_order_it_blocked");
        try {
            boolean failed = false;
            try {
                MvcResult r = place(token, json, null);
                String raw = body(r);
                failed = r.getResponse().getStatus() >= 400 || !raw.contains("\"code\":200");
            } catch (Exception e) {
                failed = true;
            }
            assertThat(failed).as("子单插入被注入异常后下单必须失败").isTrue();
        } finally {
            MallMysqlContainer.update("RENAME TABLE oms_sub_order_it_blocked TO oms_sub_order");
        }
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_order WHERE member_id=" + MEMBER_ID)).isZero();
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_order_item WHERE order_id IN"
                + " (SELECT id FROM oms_order WHERE member_id=" + MEMBER_ID + ")")).isZero();
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_sub_order")).as("回滚后子单行数不得比失败前多").isEqualTo(subsBefore);
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_D)).isEqualTo(10);
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_D)).isZero();
        assertThat(scalarLong("SELECT delete_status FROM oms_cart_item WHERE id=" + cartD)).isZero();

        // 阳性对照：故障移除后同一购物车行正常下单 1 父 1 子
        MvcResult ok = place(token, json, null);
        long orderId = json200(ok).path("data").path("order").path("id").asLong();
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_order WHERE id=" + orderId)).isEqualTo(1);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_sub_order WHERE parent_order_id=" + orderId)).isEqualTo(1);
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_D)).isEqualTo(1);
    }

    @Test
    @DisplayName("支付前整父单取消 → 全部子单 0→4、库存逐 SKU 释放一次；重复取消不二次释放")
    void cancelWholeParentClosesAllSubsAndReleasesStockOnce() throws Exception {
        String token = login(USERNAME, PASSWORD);
        long orderId = placeThreeStoreOrder(token);
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_A)).isEqualTo(1);
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_B)).isEqualTo(2);
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_C)).isEqualTo(1);

        MvcResult cancel = mockMvc.perform(post("/order/cancelUserOrder").header("Authorization", "Bearer " + token)
                .param("orderId", String.valueOf(orderId))).andReturn();
        json200(cancel);
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + orderId)).isEqualTo(4);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_sub_order WHERE parent_order_id=" + orderId
                + " AND status=4 AND close_time IS NOT NULL")).isEqualTo(3);
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_A)).isZero();
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_B)).isZero();
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_C)).isZero();
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_A)).isEqualTo(10);
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_B)).isEqualTo(10);
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_C)).isEqualTo(10);

        // 重复取消：父单 CAS 0 行即返回，库存不再释放（释放守卫会因 lock=0 报错回滚）
        MvcResult again = mockMvc.perform(post("/order/cancelUserOrder").header("Authorization", "Bearer " + token)
                .param("orderId", String.valueOf(orderId))).andReturn();
        json200(again);
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_A)).isZero();
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_B)).isZero();
        assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_C)).isZero();
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_sub_order WHERE parent_order_id=" + orderId + " AND status=4")).isEqualTo(3);
    }

    @Test
    @DisplayName("整父单超时取消同样关闭全部未支付子单并释放锁定库存")
    void timeoutCancelClosesAllSubOrders() throws Exception {
        String token = login(USERNAME, PASSWORD);
        long orderId = placeThreeStoreOrder(token);
        List<String[]> otherStatusZero = new ArrayList<>();
        try (Connection c = MallMysqlContainer.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT id, IFNULL(DATE_FORMAT(create_time,'%Y-%m-%d %H:%i:%s'),'NULL')"
                     + " FROM oms_order WHERE status=0 AND id <> " + orderId)) {
            while (rs.next()) {
                otherStatusZero.add(new String[]{rs.getString(1), rs.getString(2)});
            }
        }
        try {
            // 把其他待付款单拨到刚创建，只留本单超时，避免扫到共享夹具里的存量订单
            MallMysqlContainer.update("UPDATE oms_order SET create_time=NOW() WHERE status=0 AND id <> " + orderId);
            MallMysqlContainer.update("UPDATE oms_order SET create_time=NOW() - INTERVAL 2 DAY WHERE id=" + orderId);
            Integer cancelled = portalOrderService.cancelTimeOutOrder();
            assertThat(cancelled).isEqualTo(1);
            assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + orderId)).isEqualTo(4);
            assertThat(scalarLong("SELECT COUNT(*) FROM oms_sub_order WHERE parent_order_id=" + orderId
                    + " AND status=4 AND close_time IS NOT NULL")).isEqualTo(3);
            assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_A)).isZero();
            assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_B)).isZero();
            assertThat(scalarLong("SELECT lock_stock FROM pms_sku_stock WHERE id=" + SKU_C)).isZero();
        } finally {
            for (String[] row : otherStatusZero) {
                String value = "NULL".equals(row[1]) ? "NULL" : "'" + row[1] + "'";
                MallMysqlContainer.update("UPDATE oms_order SET create_time=" + value + " WHERE id=" + row[0]);
            }
        }
    }

    private void seedDirectOrderWithThreeShippedSubs() throws Exception {
        MallMysqlContainer.update(
                "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type, source_type,"
                        + " total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone,"
                        + " auto_confirm_day, integration, growth) VALUES (" + DIRECT_PARENT + ", " + MEMBER_ID
                        + ", 'IT-MT4-CONF-993511', NOW() - INTERVAL 5 DAY, 2, 2, 0, 1, 300.00, 300.00, 0, 0,"
                        + " 'IT 收件人', '199000993811', 7, 0, 0)",
                "INSERT INTO oms_sub_order (id, parent_order_id, sub_order_sn, merchant_id, status, total_amount, pay_amount,"
                        + " freight_amount, promotion_amount, coupon_amount, integration_amount, discount_amount, refund_status,"
                        + " legacy, delivery_time, create_time, update_time) VALUES "
                        + "(" + DIRECT_SUB_A + ", " + DIRECT_PARENT + ", 'IT-MT4-CONF-993511-" + MERCHANT_A + "', " + MERCHANT_A + ", 2, 100.00, 100.00, 0, 0, 0, 0, 0, 0, 0, NOW() - INTERVAL 10 DAY, NOW(), NOW()),"
                        + "(" + DIRECT_SUB_B + ", " + DIRECT_PARENT + ", 'IT-MT4-CONF-993511-" + MERCHANT_B + "', " + MERCHANT_B + ", 2, 100.00, 100.00, 0, 0, 0, 0, 0, 0, 0, NOW() - INTERVAL 10 DAY, NOW(), NOW()),"
                        + "(" + DIRECT_SUB_C + ", " + DIRECT_PARENT + ", 'IT-MT4-CONF-993511-" + MERCHANT_C + "', " + MERCHANT_C + ", 2, 100.00, 100.00, 0, 0, 0, 0, 0, 0, 0, NOW() - INTERVAL 10 DAY, NOW(), NOW())",
                "INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_price, product_quantity, sub_order_id)"
                        + " VALUES (" + DIRECT_ITEM_A + ", " + DIRECT_PARENT + ", 'IT-MT4-CONF-993511', " + PRODUCT_A + ", 100.00, 1, " + DIRECT_SUB_A + "),"
                        + "(" + DIRECT_ITEM_B + ", " + DIRECT_PARENT + ", 'IT-MT4-CONF-993511', " + PRODUCT_B + ", 100.00, 1, " + DIRECT_SUB_B + "),"
                        + "(" + DIRECT_ITEM_C + ", " + DIRECT_PARENT + ", 'IT-MT4-CONF-993511', " + PRODUCT_C + ", 100.00, 1, " + DIRECT_SUB_C + ")");
    }

    private MvcResult confirmSub(String token, long subOrderId) throws Exception {
        return mockMvc.perform(post("/order/confirmReceiveSubOrder").header("Authorization", "Bearer " + token)
                .param("subOrderId", String.valueOf(subOrderId))).andReturn();
    }

    private static void assertRejected(MvcResult result, String fragment) throws Exception {
        String raw = body(result);
        JsonNode root = JSON.readTree(raw);
        assertThat(root.path("code").asInt()).as("应当拒绝，响应=%s", raw).isNotEqualTo(200);
        assertThat(root.path("message").asText()).contains(fragment);
    }

    @Test
    @DisplayName("按子单确认收货：他人子单拒绝；只确认 A 父单不完成，全部确认后父单才完成并置 confirm_status；新订单走父单确认被拒")
    void partialConfirmKeepsParentOpenAndAllConfirmCompletes() throws Exception {
        seedDirectOrderWithThreeShippedSubs();
        String token = login(USERNAME, PASSWORD);
        String otherToken = login(OTHER_USERNAME, OTHER_PASSWORD);

        // 他人子单拒绝且状态不变
        assertRejected(confirmSub(otherToken, DIRECT_SUB_A), "不能确认他人订单");
        assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + DIRECT_SUB_A)).isEqualTo(2);

        // 新订单不允许父单级确认（存量兼容外的路径）
        MvcResult legacyReject = mockMvc.perform(post("/order/confirmReceiveOrder")
                .header("Authorization", "Bearer " + token).param("orderId", String.valueOf(DIRECT_PARENT))).andReturn();
        assertRejected(legacyReject, "请按子单确认收货");
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + DIRECT_PARENT)).isEqualTo(2);

        // 只确认 A：A 完成，父单仍 2、confirm_status 仍 0
        json200(confirmSub(token, DIRECT_SUB_A));
        assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + DIRECT_SUB_A)).isEqualTo(3);
        assertThat(scalarLong("SELECT receive_time IS NOT NULL FROM oms_sub_order WHERE id=" + DIRECT_SUB_A)).isEqualTo(1);
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + DIRECT_PARENT)).isEqualTo(2);
        assertThat(scalarLong("SELECT confirm_status FROM oms_order WHERE id=" + DIRECT_PARENT)).isZero();
        assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + DIRECT_SUB_B)).isEqualTo(2);
        assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + DIRECT_SUB_C)).isEqualTo(2);

        // 重复确认 A 被拒且时间戳不变
        String firstReceive = scalar("SELECT receive_time FROM oms_sub_order WHERE id=" + DIRECT_SUB_A);
        assertRejected(confirmSub(token, DIRECT_SUB_A), "还未发货");
        assertThat(scalar("SELECT receive_time FROM oms_sub_order WHERE id=" + DIRECT_SUB_A)).isEqualTo(firstReceive);

        // 只确认 B：父单仍不完成
        json200(confirmSub(token, DIRECT_SUB_B));
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + DIRECT_PARENT)).isEqualTo(2);
        assertThat(scalarLong("SELECT confirm_status FROM oms_order WHERE id=" + DIRECT_PARENT)).isZero();

        // 全部确认：父单 3 且 confirm_status=1
        json200(confirmSub(token, DIRECT_SUB_C));
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + DIRECT_PARENT)).isEqualTo(3);
        assertThat(scalarLong("SELECT confirm_status FROM oms_order WHERE id=" + DIRECT_PARENT)).isEqualTo(1);
    }

    @Test
    @DisplayName("存量订单（无子单）继续走父单确认收货兼容分支")
    void legacyOrderStillUsesParentConfirmReceive() throws Exception {
        MallMysqlContainer.update(
                "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type, source_type,"
                        + " total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone,"
                        + " auto_confirm_day) VALUES (" + DIRECT_PARENT + ", " + MEMBER_ID
                        + ", 'IT-MT4-LEGACY-1', NOW() - INTERVAL 5 DAY, 2, 2, 0, 1, 10.00, 10.00, 0, 0,"
                        + " 'IT 收件人', '199000993811', 7)");
        String token = login(USERNAME, PASSWORD);
        MvcResult result = mockMvc.perform(post("/order/confirmReceiveOrder")
                .header("Authorization", "Bearer " + token).param("orderId", String.valueOf(DIRECT_PARENT))).andReturn();
        json200(result);
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + DIRECT_PARENT)).isEqualTo(3);
        assertThat(scalarLong("SELECT confirm_status FROM oms_order WHERE id=" + DIRECT_PARENT)).isEqualTo(1);
    }

    @Test
    @DisplayName("自动确认收货售后阻断：A 子单有处理中售后被跳过，B/C 正常 2→3；阻断解除后下一次扫描 A 也能完成")
    void autoConfirmSkipsOnlySubWithActiveAfterSale() throws Exception {
        seedDirectOrderWithThreeShippedSubs();
        MallMysqlContainer.update(
                "INSERT INTO oms_order_return_apply (id, order_id, product_id, order_sn, status, create_time)"
                        + " VALUES (" + RETURN_APPLY_ID + ", " + DIRECT_PARENT + ", " + PRODUCT_A
                        + ", 'IT-MT4-CONF-993511', 1, NOW())");
        // 隔离共享夹具中其他已发货父单：本轮只扫本单
        List<String[]> others = new ArrayList<>();
        try (Connection c = MallMysqlContainer.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT id, IFNULL(auto_confirm_day,-1) FROM oms_order"
                     + " WHERE status=2 AND id <> " + DIRECT_PARENT)) {
            while (rs.next()) {
                others.add(new String[]{rs.getString(1), rs.getString(2)});
            }
        }
        try {
            MallMysqlContainer.update("UPDATE oms_order SET auto_confirm_day=999999 WHERE status=2 AND id <> " + DIRECT_PARENT);
            portalOrderService.autoConfirmReceive(200);
            assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + DIRECT_SUB_A))
                    .as("A 有处理中售后必须被跳过").isEqualTo(2);
            assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + DIRECT_SUB_B)).isEqualTo(3);
            assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + DIRECT_SUB_C)).isEqualTo(3);
            assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + DIRECT_PARENT))
                    .as("A 未完成时父单仍为进行中").isEqualTo(2);

            // 解除售后阻断：下一次扫描只推进 A，并把父单推进到已完成
            MallMysqlContainer.update("DELETE FROM oms_order_return_apply WHERE id=" + RETURN_APPLY_ID);
            MallMysqlContainer.update("UPDATE oms_sub_order SET delivery_time=NOW() - INTERVAL 10 DAY WHERE id=" + DIRECT_SUB_A);
            portalOrderService.autoConfirmReceive(200);
            assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + DIRECT_SUB_A)).isEqualTo(3);
            assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + DIRECT_PARENT)).isEqualTo(3);
            assertThat(scalarLong("SELECT confirm_status FROM oms_order WHERE id=" + DIRECT_PARENT)).isEqualTo(1);
        } finally {
            for (String[] row : others) {
                String value = "-1".equals(row[1]) ? "NULL" : row[1];
                MallMysqlContainer.update("UPDATE oms_order SET auto_confirm_day=" + value + " WHERE id=" + row[0]);
            }
        }
    }
}
