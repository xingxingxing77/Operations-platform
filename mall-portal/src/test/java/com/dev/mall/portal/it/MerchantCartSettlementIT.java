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
 * B-MT3 购物车与结算按商家分组、结算时重新校验商品当前归属。
 *
 * <p>夹具自铺三家商家（995_101/102/103）、三件商品（995_301/302/303）与三个规格（995_401/402/403），
 * 走真实 /cart/add 加购，不手写购物车行——这样 merchant_id 快照必须由服务端从 pms_product 取，
 * 客户端伪造的 merchantId 若被采信会立刻让分组归属与库里的快照对不上。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-mt3-placeholder-not-a-secret",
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
class MerchantCartSettlementIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-mt3-" + UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long MEMBER_ID = 995_801L;
    private static final long OTHER_MEMBER_ID = 995_899L;
    private static final String USERNAME = "it_mt3_user";
    private static final String PASSWORD = "it-mt3-" + Long.toHexString(System.nanoTime());
    private static final long ADDRESS_ID = 995_801L;

    private static final long MERCHANT_A = 995_101L;
    private static final long MERCHANT_B = 995_102L;
    private static final long MERCHANT_C = 995_103L;
    private static final long PRODUCT_A = 995_301L;
    private static final long PRODUCT_B = 995_302L;
    private static final long PRODUCT_C = 995_303L;
    private static final long SKU_A = 995_401L;
    private static final long SKU_B = 995_402L;
    private static final long SKU_C = 995_403L;
    private static final long COUPON_ID = 995_901L;
    private static final long OTHER_CART_ID = 995_802L;

    @Autowired
    private MockMvc mockMvc;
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
    void seed() {
        clean();
        MallMysqlContainer.update(
                "INSERT INTO ums_member (id, username, password, nickname, phone, status, member_level_id, growth, integration, create_time)"
                        + " VALUES (" + MEMBER_ID + ", '" + USERNAME + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                        + "', '" + USERNAME + "', '199000995801', 1, 1, 0, 0, NOW())",
                "INSERT INTO ums_member_receive_address (id, member_id, name, phone_number, default_status, province,"
                        + " city, region, detail_address, post_code) VALUES (" + ADDRESS_ID + ", " + MEMBER_ID
                        + ", 'IT 收件人', '199000995801', 1, '北京', '北京市', '朝阳区', 'IT 路 1 号', '100000')",
                "INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES ("
                        + MERCHANT_A + ", 'IT-MT3-A', 'IT-MT3 甲店', 1, NOW(), NOW()),"
                        + "(" + MERCHANT_B + ", 'IT-MT3-B', 'IT-MT3 乙店', 1, NOW(), NOW()),"
                        + "(" + MERCHANT_C + ", 'IT-MT3-C', 'IT-MT3 丙店', 1, NOW(), NOW())",
                "INSERT INTO pms_product (id, product_sn, name, price, publish_status, delete_status, sale, stock,"
                        + " sort, product_attribute_category_id, product_category_id, merchant_id, promotion_type,"
                        + " brand_name, sub_title, gift_growth, gift_point) VALUES "
                        + "(" + PRODUCT_A + ", 'IT-MT3-PA', 'IT-MT3 甲店商品', 100.00, 1, 0, 0, 100, 0, 1, 7, " + MERCHANT_A + ", 0, 'IT', 'it', 0, 0),"
                        + "(" + PRODUCT_B + ", 'IT-MT3-PB', 'IT-MT3 乙店商品', 200.00, 1, 0, 0, 100, 0, 1, 7, " + MERCHANT_B + ", 0, 'IT', 'it', 0, 0),"
                        + "(" + PRODUCT_C + ", 'IT-MT3-PC', 'IT-MT3 丙店商品', 300.00, 1, 0, 0, 100, 0, 1, 7, " + MERCHANT_C + ", 0, 'IT', 'it', 0, 0)",
                "INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock) VALUES "
                        + "(" + SKU_A + ", " + PRODUCT_A + ", 'IT-MT3-SA', 100.00, 100, 0),"
                        + "(" + SKU_B + ", " + PRODUCT_B + ", 'IT-MT3-SB', 200.00, 100, 0),"
                        + "(" + SKU_C + ", " + PRODUCT_C + ", 'IT-MT3-SC', 300.00, 100, 0)",
                "INSERT INTO sms_coupon (id, type, name, platform, count, amount, per_limit, min_point,"
                        + " start_time, end_time, use_type, note, publish_count, use_count, receive_count, enable_time)"
                        + " VALUES (" + COUPON_ID + ", 0, 'IT-MT3 平台券', 0, 100, 30.00, 1, 0.00,"
                        + " NOW() - INTERVAL 30 DAY, NOW() + INTERVAL 30 DAY, 0, 'it-mt3', 100, 0, 0, NOW())",
                "INSERT INTO sms_coupon_history (coupon_id, member_id, coupon_code, member_nickname, get_type,"
                        + " create_time, use_status) VALUES (" + COUPON_ID + ", " + MEMBER_ID + ", 'ITMT3', 'it_mt3', 1, NOW(), 0)");
    }

    @AfterEach
    void clean() {
        for (String key : idemKeys) {
            redis.delete(redisDatabase + ":order:idem:" + MEMBER_ID + ":" + key);
        }
        idemKeys.clear();
        MallMysqlContainer.update(
                "DELETE FROM oms_order_item WHERE order_id IN (SELECT id FROM oms_order WHERE member_id IN (" + MEMBER_ID + "," + OTHER_MEMBER_ID + "))",
                "DELETE FROM oms_order WHERE member_id IN (" + MEMBER_ID + "," + OTHER_MEMBER_ID + ")",
                "DELETE FROM oms_cart_item WHERE member_id IN (" + MEMBER_ID + "," + OTHER_MEMBER_ID + ")",
                "DELETE FROM ums_member_receive_address WHERE member_id = " + MEMBER_ID,
                "DELETE FROM ums_member WHERE id = " + MEMBER_ID,
                "DELETE FROM sms_coupon_history WHERE member_id = " + MEMBER_ID,
                "DELETE FROM sms_coupon WHERE id = " + COUPON_ID,
                "DELETE FROM pms_sku_stock WHERE id IN (" + SKU_A + "," + SKU_B + "," + SKU_C + ")",
                "DELETE FROM pms_product WHERE id IN (" + PRODUCT_A + "," + PRODUCT_B + "," + PRODUCT_C + ")",
                "DELETE FROM ums_merchant WHERE id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + ")");
    }

    private String token() throws Exception {
        String out = mockMvc.perform(post("/sso/login").param("username", USERNAME).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(out);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", out).isTrue();
        return m.group(1);
    }

    private long addCart(String token, long productId, long skuId, int quantity, Long forgedMerchantId) throws Exception {
        String json = "{\"productId\":" + productId + ",\"productSkuId\":" + skuId + ",\"quantity\":" + quantity
                + (forgedMerchantId == null ? "" : ",\"merchantId\":" + forgedMerchantId) + "}";
        MvcResult result = mockMvc.perform(post("/cart/add").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json)).andReturn();
        JsonNode root = json200(result);
        assertThat(root.path("data").path("cartId").asLong()).as("加购没返回 cartId，响应=%s", body(result)).isPositive();
        return root.path("data").path("cartId").asLong();
    }

    private JsonNode json200(MvcResult result) throws Exception {
        String raw = body(result);
        assertThat(result.getResponse().getStatus()).as("HTTP 状态不是 200，响应=%s", raw).isEqualTo(200);
        JsonNode root = JSON.readTree(raw);
        assertThat(root.path("code").asInt()).as("响应 code 不是 200，响应=%s", raw).isEqualTo(200);
        return root;
    }

    private String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    private MvcResult grouped(String token, String forgedMerchantParam) throws Exception {
        var builder = get("/cart/grouped").header("Authorization", "Bearer " + token);
        if (forgedMerchantParam != null) {
            builder = builder.param("merchantId", forgedMerchantParam);
        }
        return mockMvc.perform(builder).andReturn();
    }

    private MvcResult confirm(String token, String cartIdsJson) throws Exception {
        return mockMvc.perform(post("/order/generateConfirmOrder").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(cartIdsJson)).andReturn();
    }

    private MvcResult calc(String token, Long couponId, String cartIdsJson) throws Exception {
        String body = "{\"cartIds\":" + cartIdsJson
                + (couponId == null ? "" : ",\"couponId\":" + couponId)
                + ",\"memberReceiveAddressId\":" + ADDRESS_ID + "}";
        return mockMvc.perform(post("/order/calcAmount").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }

    private MvcResult place(String token, String cartIdsJson, String idemKey) throws Exception {
        String body = "{\"cartIds\":" + cartIdsJson + ",\"memberReceiveAddressId\":" + ADDRESS_ID + ",\"payType\":0}";
        var builder = post("/order/generateOrder").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body);
        if (idemKey != null) {
            if (!idemKeys.contains(idemKey)) {
                idemKeys.add(idemKey);
            }
            builder = builder.header("X-Mall-Order-Idem", idemKey);
        }
        return mockMvc.perform(builder).andReturn();
    }

    /** 归属变化拒单的稳定形状：body code 恰为 409 且 message 带 ORDER_MERCHANT_CHANGED。 */
    private void assertMerchantChanged(MvcResult result) throws Exception {
        String raw = body(result);
        JsonNode root = JSON.readTree(raw);
        assertThat(root.path("code").asInt()).as("归属变化拒单 body code 必须为 409，响应=%s", raw).isEqualTo(409);
        assertThat(root.path("message").asText()).as("要能指得出 ORDER_MERCHANT_CHANGED，响应=%s", raw)
                .contains("ORDER_MERCHANT_CHANGED");
    }

    private static JsonNode groupOf(JsonNode groups, long merchantId) {
        for (JsonNode group : groups) {
            if (group.path("merchantId").asLong() == merchantId) {
                return group;
            }
        }
        return null;
    }

    private static BigDecimal sumItemCoupon(JsonNode group) {
        BigDecimal sum = BigDecimal.ZERO;
        for (JsonNode item : group.path("items")) {
            sum = sum.add(item.path("couponAmount").decimalValue());
        }
        return sum;
    }

    private static String queryScalar(String sql) throws Exception {
        try (Connection c = MallMysqlContainer.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    // ===== 验收 1 + 4 + N23：三店混购分组、小计和等于总小计、只看本人、伪造参数不改归属 =====

    @Test
    @DisplayName("三店混购 → /cart/grouped 返回 3 组；组内小计之和=总小计；伪造 merchantId 与别人购物车都不生效")
    void groupedCartByMerchantAndIgnoresForgedParams() throws Exception {
        String token = token();
        long cartA = addCart(token, PRODUCT_A, SKU_A, 1, 999_999L);
        long cartB = addCart(token, PRODUCT_B, SKU_B, 2, null);
        long cartC = addCart(token, PRODUCT_C, SKU_C, 1, null);

        // 服务端快照：库里的 merchant_id 必须来自 pms_product，而不是请求体伪造的 999999
        assertThat(queryScalar("SELECT CAST(merchant_id AS CHAR) FROM oms_cart_item WHERE id=" + cartA))
                .as("加购快照必须取商品当前归属，忽略客户端自报").isEqualTo(String.valueOf(MERCHANT_A));
        assertThat(queryScalar("SELECT CAST(merchant_id AS CHAR) FROM oms_cart_item WHERE id=" + cartB))
                .isEqualTo(String.valueOf(MERCHANT_B));
        assertThat(queryScalar("SELECT CAST(merchant_id AS CHAR) FROM oms_cart_item WHERE id=" + cartC))
                .isEqualTo(String.valueOf(MERCHANT_C));

        // 另一个会员的购物车行：无论如何都不许出现在当前会员的分组里
        MallMysqlContainer.update(
                "INSERT INTO oms_cart_item (id, product_id, product_sku_id, member_id, quantity, price, product_name,"
                        + " delete_status, merchant_id) VALUES (" + OTHER_CART_ID + ", " + PRODUCT_C + ", " + SKU_C
                        + ", " + OTHER_MEMBER_ID + ", 10, 300.00, '别人家的购物车行', 0, " + MERCHANT_C + ")");

        MvcResult result = grouped(token, String.valueOf(MERCHANT_B));
        JsonNode root = json200(result);
        JsonNode data = root.path("data");
        JsonNode groups = data.path("groups");
        assertThat(groups.isArray()).as("响应必须带 groups 数组，响应=%s", body(result)).isTrue();
        assertThat(groups.size()).as("三店混购应返回 3 组，响应=%s", body(result)).isEqualTo(3);

        JsonNode a = groupOf(groups, MERCHANT_A);
        JsonNode b = groupOf(groups, MERCHANT_B);
        JsonNode c = groupOf(groups, MERCHANT_C);
        assertThat(a).as("缺甲店分组").isNotNull();
        assertThat(b).as("缺乙店分组").isNotNull();
        assertThat(c).as("缺丙店分组").isNotNull();
        assertThat(a.path("merchantName").asText()).isEqualTo("IT-MT3 甲店");
        assertThat(b.path("merchantName").asText()).isEqualTo("IT-MT3 乙店");
        assertThat(c.path("merchantName").asText()).isEqualTo("IT-MT3 丙店");

        assertThat(a.path("subtotal").decimalValue()).isEqualByComparingTo("100.00");
        assertThat(b.path("subtotal").decimalValue()).isEqualByComparingTo("400.00");
        assertThat(c.path("subtotal").decimalValue()).isEqualByComparingTo("300.00");
        assertThat(a.path("items").size()).isEqualTo(1);
        assertThat(a.path("items").get(0).path("id").asLong()).isEqualTo(cartA);
        assertThat(b.path("items").get(0).path("quantity").asInt()).isEqualTo(2);
        assertThat(c.path("items").get(0).path("id").asLong()).isEqualTo(cartC);

        BigDecimal groupSum = a.path("subtotal").decimalValue()
                .add(b.path("subtotal").decimalValue())
                .add(c.path("subtotal").decimalValue());
        assertThat(data.path("totalSubtotal").decimalValue())
                .as("组内小计之和必须等于总小计").isEqualByComparingTo(groupSum)
                .isEqualByComparingTo("800.00");

        // 当前会员自己的 3 行购物车，别人的那一行与伪造 query 都不改变结果
        for (JsonNode group : groups) {
            for (JsonNode item : group.path("items")) {
                assertThat(item.path("id").asLong()).isNotEqualTo(OTHER_CART_ID);
            }
        }
        assertThat(groupOf(groups, MERCHANT_A).path("items").size()).isEqualTo(1);
        assertThat(queryScalar("SELECT CAST(merchant_id AS CHAR) FROM oms_cart_item WHERE id=" + cartA))
                .as("查询参数伪造 merchantId 不得回写购物车归属").isEqualTo(String.valueOf(MERCHANT_A));
    }

    // ===== 验收 3 + 4 + N24/N25：结算预览分组与购物车一致；平台券可用且明细可追溯 =====

    @Test
    @DisplayName("结算确认与试算都按商家分组，组小计与购物车一致；平台券减 30 且每个明细看得到分摊额")
    void settlementPreviewGroupsMatchCartAndCouponIsTraceable() throws Exception {
        String token = token();
        long cartA = addCart(token, PRODUCT_A, SKU_A, 1, null);
        long cartB = addCart(token, PRODUCT_B, SKU_B, 2, null);
        long cartC = addCart(token, PRODUCT_C, SKU_C, 1, null);
        String cartIds = "[" + cartA + "," + cartB + "," + cartC + "]";

        MvcResult groupedResult = grouped(token, null);
        JsonNode cartGroups = json200(groupedResult).path("data").path("groups");
        BigDecimal cartTotal = new BigDecimal("800.00");
        assertThat(cartGroups.size()).isEqualTo(3);

        // generateConfirmOrder 现有形状不破坏（cartPromotionItemList / calcAmount 仍在），并新增 merchantGroups
        MvcResult confirmResult = confirm(token, cartIds);
        JsonNode confirmData = json200(confirmResult).path("data");
        assertThat(confirmData.path("cartPromotionItemList").size()).isEqualTo(3);
        JsonNode confirmGroups = confirmData.path("merchantGroups");
        assertThat(confirmGroups.isArray()).as("确认单响应缺 merchantGroups").isTrue();
        assertThat(confirmGroups.size()).isEqualTo(3);
        for (long merchantId : List.of(MERCHANT_A, MERCHANT_B, MERCHANT_C)) {
            JsonNode preview = groupOf(confirmGroups, merchantId);
            assertThat(preview).as("确认单缺商家 %s 分组", merchantId).isNotNull();
            JsonNode cartGroup = groupOf(cartGroups, merchantId);
            assertThat(preview.path("subtotal").decimalValue())
                    .as("确认单分组小计必须等于购物车同商家小计（商家 %s）", merchantId)
                    .isEqualByComparingTo(cartGroup.path("subtotal").decimalValue());
            assertThat(preview.path("merchantName").asText()).isEqualTo(cartGroup.path("merchantName").asText());
        }
        assertThat(confirmData.path("calcAmount").path("payAmount").decimalValue()).isEqualByComparingTo(cartTotal);

        // 传他人 cartId 不可用（按会员取购物车）：多带一个不属于本人的 id，结果仍是 3 组
        MallMysqlContainer.update(
                "INSERT INTO oms_cart_item (id, product_id, product_sku_id, member_id, quantity, price, product_name,"
                        + " delete_status, merchant_id) VALUES (" + OTHER_CART_ID + ", " + PRODUCT_C + ", " + SKU_C
                        + ", " + OTHER_MEMBER_ID + ", 1, 300.00, '别人的结算项', 0, " + MERCHANT_C + ")");
        JsonNode withOther = json200(confirm(token, "[" + cartA + "," + cartB + "," + cartC + "," + OTHER_CART_ID + "]"));
        assertThat(withOther.path("data").path("merchantGroups").size()).isEqualTo(3);
        for (JsonNode group : withOther.path("data").path("merchantGroups")) {
            for (JsonNode item : group.path("items")) {
                assertThat(item.path("cartId").asLong()).isNotEqualTo(OTHER_CART_ID);
            }
        }

        // calcAmount：平台券仍可用，券额分摊到组、再分摊到明细
        MvcResult calcResult = calc(token, COUPON_ID, cartIds);
        JsonNode calcData = json200(calcResult).path("data");
        assertThat(calcData.path("totalAmount").decimalValue()).isEqualByComparingTo(cartTotal);
        assertThat(calcData.path("couponAmount").decimalValue())
                .as("平台券面额 30 必须真的抵掉").isEqualByComparingTo("30.00");
        assertThat(calcData.path("payAmount").decimalValue()).isEqualByComparingTo("770.00");

        JsonNode calcGroups = calcData.path("merchantGroups");
        assertThat(calcGroups.isArray()).as("试算响应缺 merchantGroups").isTrue();
        assertThat(calcGroups.size()).isEqualTo(3);
        BigDecimal groupCouponSum = BigDecimal.ZERO;
        BigDecimal itemCouponSum = BigDecimal.ZERO;
        boolean sawPositiveItemCoupon = false;
        for (long merchantId : List.of(MERCHANT_A, MERCHANT_B, MERCHANT_C)) {
            JsonNode group = groupOf(calcGroups, merchantId);
            assertThat(group).as("试算缺商家 %s 分组", merchantId).isNotNull();
            JsonNode cartGroup = groupOf(cartGroups, merchantId);
            assertThat(group.path("subtotal").decimalValue())
                    .as("试算分组小计与购物车一致（商家 %s）", merchantId)
                    .isEqualByComparingTo(cartGroup.path("subtotal").decimalValue());
            BigDecimal itemCoupon = sumItemCoupon(group);
            assertThat(itemCoupon)
                    .as("组内明细券额之和必须等于该组券额（商家 %s）", merchantId)
                    .isEqualByComparingTo(group.path("couponAmount").decimalValue());
            assertThat(group.path("payAmount").decimalValue())
                    .as("组应付 = 小计 − 该组券额（商家 %s）", merchantId)
                    .isEqualByComparingTo(group.path("subtotal").decimalValue()
                            .subtract(group.path("couponAmount").decimalValue()));
            groupCouponSum = groupCouponSum.add(group.path("couponAmount").decimalValue());
            itemCouponSum = itemCouponSum.add(itemCoupon);
            for (JsonNode item : group.path("items")) {
                if (item.path("couponAmount").decimalValue().compareTo(BigDecimal.ZERO) > 0) {
                    sawPositiveItemCoupon = true;
                }
            }
        }
        assertThat(groupCouponSum).as("各组件券额之和必须等于整单券额").isEqualByComparingTo("30.00");
        assertThat(itemCouponSum).as("所有明细券额之和必须等于整单券额").isEqualByComparingTo("30.00");
        assertThat(sawPositiveItemCoupon).as("至少要有一条明细看得到正数券分摊额").isTrue();
    }

    // ===== 验收 2 + N26：加购后商品换商家 → 结算拒绝，不生成旧商家订单；恢复后正常下单（阳性对照） =====

    @Test
    @DisplayName("加购后一行商品换商家 → 试算/确认/下单都报 409 ORDER_MERCHANT_CHANGED 且 0 新单；同幂等键重试不被拦；恢复归属后能正常下单")
    void changedMerchantIsRejectedAtSettlementAndNoOrderIsCreated() throws Exception {
        String token = token();
        long cartA = addCart(token, PRODUCT_A, SKU_A, 1, null);
        long cartB = addCart(token, PRODUCT_B, SKU_B, 1, null);
        String cartIds = "[" + cartA + "," + cartB + "]";

        // 模拟脏数据/并发：两行里只有 A 的归属被改成乙店，B 仍与快照一致（验证逐行校验，不是只看第一行/任一命中）
        MallMysqlContainer.update("UPDATE pms_product SET merchant_id=" + MERCHANT_B + " WHERE id=" + PRODUCT_A);

        assertMerchantChanged(calc(token, null, cartIds));
        assertMerchantChanged(confirm(token, cartIds));

        String idemKey = "it-mt3-idem-" + System.nanoTime();
        assertMerchantChanged(place(token, cartIds, idemKey));
        // 同一幂等键立刻重试：失败必须释放 pending 占位，否则这里会被「订单正在处理中」误拦
        assertMerchantChanged(place(token, cartIds, idemKey));
        assertThat(queryScalar("SELECT CAST(COUNT(*) AS CHAR) FROM oms_order WHERE member_id=" + MEMBER_ID))
                .as("被拒后不许留下任何父单").isEqualTo("0");
        assertThat(queryScalar("SELECT CAST(COUNT(*) AS CHAR) FROM oms_order_item WHERE order_id IN"
                + " (SELECT id FROM oms_order WHERE member_id=" + MEMBER_ID + ")"))
                .as("被拒后不许留下任何订单明细").isEqualTo("0");
        assertThat(queryScalar("SELECT CAST(delete_status AS CHAR) FROM oms_cart_item WHERE id=" + cartA))
                .as("被拒后购物车行不能被消费掉").isEqualTo("0");
        assertThat(queryScalar("SELECT CAST(merchant_id AS CHAR) FROM oms_cart_item WHERE id=" + cartA))
                .as("购物车快照保持加购时的旧归属").isEqualTo(String.valueOf(MERCHANT_A));

        // 阳性对照：把商品归属改回甲店，同一购物车行与同一幂等键都能正常试算并下单
        MallMysqlContainer.update("UPDATE pms_product SET merchant_id=" + MERCHANT_A + " WHERE id=" + PRODUCT_A);
        JsonNode calcOk = json200(calc(token, null, cartIds));
        assertThat(calcOk.path("data").path("payAmount").decimalValue()).isEqualByComparingTo("300.00");
        MvcResult placed = place(token, cartIds, idemKey);
        assertThat(json200(placed).path("code").asInt()).isEqualTo(200);
        assertThat(queryScalar("SELECT CAST(COUNT(*) AS CHAR) FROM oms_order WHERE member_id=" + MEMBER_ID))
                .as("恢复归属后应能正常生成 1 单").isEqualTo("1");
    }
}
