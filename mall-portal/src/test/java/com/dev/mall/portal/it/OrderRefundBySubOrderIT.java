package com.dev.mall.portal.it;

import cn.hutool.crypto.digest.BCrypt;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.dev.mall.portal.aftersale.dto.RefundContext;
import com.dev.mall.portal.payment.service.AlipayRefundService;
import com.dev.mall.portal.aftersale.channel.LocalStubRefundChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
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
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B-MT5 按子单售后/退款（T07~T12 主链）：卖三方订单后按明细退货、子单 refund_status 投影、
 * 部分退不返券、整父单全退返券一次、抵扣积分退回/赠送积分成长值按累计比例冲销、
 * 累计额度与退款请求号幂等、会员申诉时限。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-mt5-placeholder-not-a-secret",
        "mall.refund.channel=local",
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
class OrderRefundBySubOrderIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-mt5-" + UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long MEMBER_ID = 994_801L;
    private static final long OTHER_MEMBER_ID = 994_899L;
    private static final String USERNAME = "it_mt5_user";
    private static final String OTHER_USERNAME = "it_mt5_other";
    private static final String PASSWORD = "it-mt5-" + Long.toHexString(System.nanoTime());
    private static final long MERCHANT_A = 994_101L;
    private static final long MERCHANT_B = 994_102L;
    private static final long MERCHANT_C = 994_103L;
    private static final long ORDER_ID = 994_501L;
    private static final long ORDER_QUOTA_ID = 994_511L;
    private static final long SUB_A = 994_601L;
    private static final long SUB_B = 994_602L;
    private static final long SUB_C = 994_603L;
    private static final long SUB_D = 994_611L;
    private static final long ITEM_X = 994_701L;
    private static final long ITEM_Y = 994_702L;
    private static final long ITEM_Z = 994_703L;
    private static final long ITEM_W = 994_704L;
    private static final long ITEM_Q = 994_711L;
    private static final long ITEM_R = 994_712L;
    private static final long COUPON_ID = 994_901L;
    private static final String ORDER_SN = "IT-MT5-994501";
    private static final String ORDER_QUOTA_SN = "IT-MT5-994511";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private AlipayRefundService refundService;
    @Autowired
    private LocalStubRefundChannel channel;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.register(registry);
        registry.add("sa-token.jwt-secret-key", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void seed() {
        clean();
        MallMysqlContainer.update(
                "INSERT INTO ums_member (id, username, password, nickname, phone, status, member_level_id, growth, integration, create_time)"
                        + " VALUES (" + MEMBER_ID + ", '" + USERNAME + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                        + "', '" + USERNAME + "', '199000994801', 1, 1, 100, 500, NOW())",
                "INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES "
                        + "(" + MERCHANT_A + ", 'IT-MT5-A', 'IT-MT5 甲店', 1, NOW(), NOW()),"
                        + "(" + MERCHANT_B + ", 'IT-MT5-B', 'IT-MT5 乙店', 1, NOW(), NOW()),"
                        + "(" + MERCHANT_C + ", 'IT-MT5-C', 'IT-MT5 丙店', 1, NOW(), NOW())",
                "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type, source_type,"
                        + " total_amount, pay_amount, use_integration, integration, growth, coupon_id, confirm_status,"
                        + " delete_status, receiver_name, receiver_phone) VALUES "
                        + "(" + ORDER_ID + ", " + MEMBER_ID + ", '" + ORDER_SN + "', NOW(), 1, 2, 0, 1,"
                        + " 90.00, 90.00, 100, 50, 30, " + COUPON_ID + ", 0, 0, 'IT 收件人', '199000994801'),"
                        + "(" + ORDER_QUOTA_ID + ", " + MEMBER_ID + ", '" + ORDER_QUOTA_SN + "', NOW(), 1, 2, 0, 1,"
                        + " 55.00, 55.00, 0, 0, 0, NULL, 0, 0, 'IT 收件人', '199000994801')",
                "INSERT INTO oms_sub_order (id, parent_order_id, sub_order_sn, merchant_id, status, total_amount, pay_amount,"
                        + " freight_amount, promotion_amount, coupon_amount, integration_amount, discount_amount, refund_status, legacy,"
                        + " create_time, update_time) VALUES "
                        + "(" + SUB_A + ", " + ORDER_ID + ", 'IT-MT5-994501-A', " + MERCHANT_A + ", 1, 50.00, 50.00, 0, 0, 0, 0, 0, 0, 0, NOW(), NOW()),"
                        + "(" + SUB_B + ", " + ORDER_ID + ", 'IT-MT5-994501-B', " + MERCHANT_B + ", 1, 25.00, 25.00, 0, 0, 0, 0, 0, 0, 0, NOW(), NOW()),"
                        + "(" + SUB_C + ", " + ORDER_ID + ", 'IT-MT5-994501-C', " + MERCHANT_C + ", 1, 15.00, 15.00, 0, 0, 0, 0, 0, 0, 0, NOW(), NOW()),"
                        + "(" + SUB_D + ", " + ORDER_QUOTA_ID + ", 'IT-MT5-994511-D', " + MERCHANT_A + ", 1, 55.00, 55.00, 0, 0, 0, 0, 0, 0, 0, NOW(), NOW())",
                "INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_attr, product_pic,"
                        + " product_price, product_quantity, real_amount, sub_order_id) VALUES "
                        + "(" + ITEM_X + ", " + ORDER_ID + ", '" + ORDER_SN + "', 994311, '商品X', '红', '', 40.00, 1, 30.00, " + SUB_A + "),"
                        + "(" + ITEM_Y + ", " + ORDER_ID + ", '" + ORDER_SN + "', 994312, '商品Y', '蓝', '', 30.00, 1, 20.00, " + SUB_A + "),"
                        + "(" + ITEM_Z + ", " + ORDER_ID + ", '" + ORDER_SN + "', 994313, '商品Z', '绿', '', 35.00, 1, 25.00, " + SUB_B + "),"
                        + "(" + ITEM_W + ", " + ORDER_ID + ", '" + ORDER_SN + "', 994314, '商品W', '黑', '', 25.00, 1, 15.00, " + SUB_C + "),"
                        + "(" + ITEM_Q + ", " + ORDER_QUOTA_ID + ", '" + ORDER_QUOTA_SN + "', 994315, '商品Q', '白', '', 60.00, 2, 50.00, " + SUB_D + "),"
                        + "(" + ITEM_R + ", " + ORDER_QUOTA_ID + ", '" + ORDER_QUOTA_SN + "', 994316, '商品R', '灰', '', 12.00, 1, 10.00, " + SUB_D + ")",
                "INSERT INTO sms_coupon (id, type, name, platform, count, amount, per_limit, min_point,"
                        + " start_time, end_time, use_type, note, publish_count, use_count, receive_count, enable_time)"
                        + " VALUES (" + COUPON_ID + ", 0, 'IT-MT5 平台券', 0, 100, 10.00, 1, 0.00,"
                        + " NOW() - INTERVAL 30 DAY, NOW() + INTERVAL 30 DAY, 0, 'it-mt5', 100, 1, 1, NOW())",
                "INSERT INTO sms_coupon_history (coupon_id, member_id, coupon_code, member_nickname, get_type,"
                        + " create_time, use_status, order_id, order_sn) VALUES (" + COUPON_ID + ", " + MEMBER_ID + ","
                        + " 'ITMT5', 'it_mt5', 1, NOW(), 1, " + ORDER_ID + ", '" + ORDER_SN + "')");
    }

    @AfterEach
    void clean() {
        MallMysqlContainer.update(
                "DELETE FROM oms_refund_side_effect_fail_log WHERE order_id IN (" + ORDER_ID + "," + ORDER_QUOTA_ID + ")",
                "DELETE FROM oms_order_return_apply WHERE order_id IN (" + ORDER_ID + "," + ORDER_QUOTA_ID + ")",
                "DELETE FROM oms_order_item WHERE order_id IN (" + ORDER_ID + "," + ORDER_QUOTA_ID + ")",
                "DELETE FROM oms_sub_order WHERE parent_order_id IN (" + ORDER_ID + "," + ORDER_QUOTA_ID + ")",
                "DELETE FROM oms_order WHERE id IN (" + ORDER_ID + "," + ORDER_QUOTA_ID + ")",
                "DELETE FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID,
                "DELETE FROM sms_coupon WHERE id = " + COUPON_ID,
                "DELETE FROM ums_merchant WHERE id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + ")",
                "DELETE FROM ums_member WHERE id IN (" + MEMBER_ID + "," + OTHER_MEMBER_ID + ")");
    }

    private String token() throws Exception {
        String out = mockMvc.perform(post("/sso/login").param("username", USERNAME).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(out);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", out).isTrue();
        return m.group(1);
    }

    private JsonNode createApply(String token, String json) throws Exception {
        MvcResult result = mockMvc.perform(post("/returnApply/create")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("HTTP 状态不是 200，响应=%s", body).isEqualTo(200);
        return JSON.readTree(body);
    }

    private long applyIdByRequestNo(String requestNo) {
        return MallMysqlContainer.scalarLong(
                "SELECT id FROM oms_order_return_apply WHERE refund_request_no = '" + requestNo + "'");
    }

    private long createAndRefund(String token, long orderId, long orderItemId, int qty, String requestNo) throws Exception {
        JsonNode root = createApply(token, "{\"orderId\":" + orderId + ",\"orderItemId\":" + orderItemId
                + ",\"returnQuantity\":" + qty + ",\"refundRequestNo\":\"" + requestNo + "\","
                + "\"returnName\":\"IT\",\"returnPhone\":\"199000994801\",\"reason\":\"IT\",\"description\":\"IT\"}");
        assertThat(root.path("code").asInt()).as("创建售后失败：%s", root).isEqualTo(200);
        long applyId = applyIdByRequestNo(requestNo);
        assertThat(applyId).as("售后单未落库").isPositive();
        MallMysqlContainer.update(
                "UPDATE oms_order_return_apply SET status = 2, company_no = 'SF" + applyId + "' WHERE id = " + applyId);
        RefundContext ctx = refundService.refund(applyId, "it-admin");
        assertThat(ctx.getRefundStatus()).as("退款状态应为成功").isEqualTo(1);
        return applyId;
    }

    @Test
    @DisplayName("T07/T09/T10：三店按子单分件退款 → 子单 refund_status 投影、部分不返券、全退返券一次、积分按累计比例冲销")
    void partialAndFullRefundProjectionAndCumulativeSideEffects() throws Exception {
        String token = token();

        long applyX = createAndRefund(token, ORDER_ID, ITEM_X, 1, "REQ-X");
        assertThat(MallMysqlContainer.scalarLong("SELECT sub_order_id FROM oms_order_return_apply WHERE id = " + applyX))
                .isEqualTo(SUB_A);
        assertThat(MallMysqlContainer.scalarLong("SELECT merchant_id FROM oms_order_return_apply WHERE id = " + applyX))
                .isEqualTo(MERCHANT_A);
        assertThat(MallMysqlContainer.scalarLong("SELECT order_item_id FROM oms_order_return_apply WHERE id = " + applyX))
                .isEqualTo(ITEM_X);
        assertThat(MallMysqlContainer.scalarLong("SELECT return_quantity FROM oms_order_return_apply WHERE id = " + applyX))
                .isEqualTo(1L);
        assertThat(new BigDecimal(MallMysqlContainer.scalarString(
                "SELECT return_amount FROM oms_order_return_apply WHERE id = " + applyX)))
                .isEqualByComparingTo("30.00");
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_A))
                .as("A 子单只退 X，应为部分退(2)").isEqualTo(2);
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_B)).isZero();
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_C)).isZero();
        assertThat(MallMysqlContainer.scalarLong("SELECT status FROM oms_order WHERE id = " + ORDER_ID))
                .as("父单状态不因退款重算").isEqualTo(1L);
        assertThat(MallMysqlContainer.scalarLong("SELECT use_status FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID))
                .as("部分退款不返券").isEqualTo(1L);
        // X=30/90：抵扣积分退 33，赠送积分冲 17，成长值冲 10 → 净积分 500+33-17=516，成长值 100-10=90
        assertThat(MallMysqlContainer.scalarLong("SELECT integration FROM ums_member WHERE id = " + MEMBER_ID)).isEqualTo(516L);
        assertThat(MallMysqlContainer.scalarLong("SELECT growth FROM ums_member WHERE id = " + MEMBER_ID)).isEqualTo(90L);
        assertThat(new BigDecimal(MallMysqlContainer.scalarString(
                "SELECT return_amount FROM oms_order_return_apply WHERE id = " + applyX)))
                .isEqualByComparingTo("30.00");

        // 已退成功的申请重复发起：直接短路，余额与券不再变化
        refundService.refund(applyX, "it-admin");
        assertThat(MallMysqlContainer.scalarLong("SELECT integration FROM ums_member WHERE id = " + MEMBER_ID)).isEqualTo(516L);
        assertThat(MallMysqlContainer.scalarLong("SELECT growth FROM ums_member WHERE id = " + MEMBER_ID)).isEqualTo(90L);

        createAndRefund(token, ORDER_ID, ITEM_Y, 1, "REQ-Y");
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_A))
                .as("A 子单 X+Y 累计 50=子单实付，应全部退(3)").isEqualTo(3);
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_B)).isZero();
        assertThat(MallMysqlContainer.scalarLong("SELECT use_status FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID))
                .as("整父单尚未全退，仍不返券").isEqualTo(1L);
        // 累计 50/90：目标退回 56、冲销积分 28、成长值 17 → 积分 516+23-11=528，成长值 90-7=83
        assertThat(MallMysqlContainer.scalarLong("SELECT integration FROM ums_member WHERE id = " + MEMBER_ID)).isEqualTo(528L);
        assertThat(MallMysqlContainer.scalarLong("SELECT growth FROM ums_member WHERE id = " + MEMBER_ID)).isEqualTo(83L);

        createAndRefund(token, ORDER_ID, ITEM_Z, 1, "REQ-Z");
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_B)).isEqualTo(3);
        assertThat(MallMysqlContainer.scalarLong("SELECT use_status FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID))
                .as("还差 C 子单 W，仍不返券").isEqualTo(1L);

        createAndRefund(token, ORDER_ID, ITEM_W, 1, "REQ-W");
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_C)).isEqualTo(3);
        assertThat(MallMysqlContainer.scalarLong("SELECT use_status FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID))
                .as("整父单全部明细全部数量都退款成功，返券一次").isZero();
        assertThat(MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM sms_coupon_history WHERE coupon_id = " + COUPON_ID
                + " AND use_status = 0 AND order_id IS NULL")).isEqualTo(1L);
        assertThat(MallMysqlContainer.scalarLong("SELECT integration FROM ums_member WHERE id = " + MEMBER_ID))
                .as("全退后净积分回到 500+100-50=550").isEqualTo(550L);
        assertThat(MallMysqlContainer.scalarLong("SELECT growth FROM ums_member WHERE id = " + MEMBER_ID))
                .as("全退后成长值 100-30=70").isEqualTo(70L);
        assertThat(MallMysqlContainer.scalarLong("SELECT status FROM oms_order WHERE id = " + ORDER_ID))
                .as("退款全程不重算父单状态").isEqualTo(1L);
        assertThat(MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM oms_order_return_apply WHERE refund_request_no IN ('REQ-X','REQ-Y','REQ-Z','REQ-W') AND refund_status = 1"))
                .isEqualTo(4L);

        // P5-02 列表/详情带子单字段
        MvcResult listResult = mockMvc.perform(get("/returnApply/list?pageSize=10&pageNum=1")
                .header("Authorization", "Bearer " + token)).andReturn();
        JsonNode list = JSON.readTree(listResult.getResponse().getContentAsString());
        assertThat(list.path("data").path("list").toString()).contains("\"subOrderId\":" + SUB_A)
                .contains("\"returnQuantity\":1");
        MvcResult detailResult = mockMvc.perform(get("/returnApply/detail/" + applyX)
                .header("Authorization", "Bearer " + token)).andReturn();
        JsonNode detail = JSON.readTree(detailResult.getResponse().getContentAsString());
        assertThat(detail.path("data").path("subOrderId").asLong()).isEqualTo(SUB_A);
        assertThat(detail.path("data").path("orderItemId").asLong()).isEqualTo(ITEM_X);
        assertThat(detail.path("data").path("returnQuantity").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("T08/T11：累计额度（明细数量/明细实付/子单商品实付）与 refundRequestNo 幂等、伪造 merchantId 被忽略")
    void quotaAndRequestNoIdempotency() throws Exception {
        String token = token();
        JsonNode first = createApply(token, "{\"orderId\":" + ORDER_QUOTA_ID + ",\"orderItemId\":" + ITEM_Q
                + ",\"returnQuantity\":1,\"refundRequestNo\":\"REQ-DUP\",\"merchantId\":999999,\"subOrderId\":999999,"
                + "\"returnName\":\"IT\",\"returnPhone\":\"199000994801\"}");
        assertThat(first.path("code").asInt()).as("第一笔应成功：%s", first).isEqualTo(200);
        long applyId = applyIdByRequestNo("REQ-DUP");
        assertThat(MallMysqlContainer.scalarLong("SELECT sub_order_id FROM oms_order_return_apply WHERE id = " + applyId))
                .as("服务端从明细推导子单，忽略自报 subOrderId").isEqualTo(SUB_D);
        assertThat(MallMysqlContainer.scalarLong("SELECT merchant_id FROM oms_order_return_apply WHERE id = " + applyId))
                .as("忽略自报 merchantId，落子单归属商家").isEqualTo(MERCHANT_A);
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_D))
                .as("待处理申请使子单投影为处理中(1)").isEqualTo(1L);

        // 同请求号同内容重复提交：幂等成功且不新增行
        JsonNode duplicate = createApply(token, "{\"orderId\":" + ORDER_QUOTA_ID + ",\"orderItemId\":" + ITEM_Q
                + ",\"returnQuantity\":1,\"refundRequestNo\":\"REQ-DUP\",\"returnName\":\"IT\",\"returnPhone\":\"199000994801\"}");
        assertThat(duplicate.path("code").asInt()).isEqualTo(200);
        assertThat(MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM oms_order_return_apply WHERE refund_request_no = 'REQ-DUP'"))
                .isEqualTo(1L);

        // 同请求号不同申请 → DUPLICATE_REQUEST
        JsonNode conflict = createApply(token, "{\"orderId\":" + ORDER_QUOTA_ID + ",\"orderItemId\":" + ITEM_R
                + ",\"returnQuantity\":1,\"refundRequestNo\":\"REQ-DUP\",\"returnName\":\"IT\",\"returnPhone\":\"199000994801\"}");
        assertThat(conflict.path("code").asInt()).isNotEqualTo(200);
        assertThat(conflict.path("message").asText()).contains("RETURN_APPLY_DUPLICATE_REQUEST");

        // 同明细数量超过购买数量（Q 买 2，已申请 1，再申请 2）
        JsonNode overQty = createApply(token, "{\"orderId\":" + ORDER_QUOTA_ID + ",\"orderItemId\":" + ITEM_Q
                + ",\"returnQuantity\":2,\"refundRequestNo\":\"REQ-OVER-QTY\",\"returnName\":\"IT\",\"returnPhone\":\"199000994801\"}");
        assertThat(overQty.path("code").asInt()).isNotEqualTo(200);
        assertThat(overQty.path("message").asText()).contains("RETURN_APPLY_OVER_REFUND");

        // 子单商品实付上限 55：Q 已占 50，再申请 R 的 10（R 自身明细额度 10 允许）→ 子单超限拒绝
        JsonNode overSub = createApply(token, "{\"orderId\":" + ORDER_QUOTA_ID + ",\"orderItemId\":" + ITEM_R
                + ",\"returnQuantity\":1,\"refundRequestNo\":\"REQ-OVER-SUB\",\"returnName\":\"IT\",\"returnPhone\":\"199000994801\"}");
        assertThat(overSub.path("code").asInt()).isNotEqualTo(200);
        assertThat(overSub.path("message").asText()).contains("RETURN_APPLY_OVER_REFUND");
        assertThat(MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM oms_order_return_apply WHERE order_id = " + ORDER_QUOTA_ID))
                .isEqualTo(1L);

        // 同一子单另一明细额度独立：直接把 R 申请带新请求号但先让 Q 被拒绝后可成功（这里只验拒绝不影响已存单）
        assertThat(MallMysqlContainer.scalarLong("SELECT order_item_id FROM oms_order_return_apply WHERE refund_request_no = 'REQ-DUP'"))
                .isEqualTo(ITEM_Q);
    }

    @Test
    @DisplayName("P5-05：会员仅能对本人已拒绝售后、在可配置时限内申诉；超时返回 ARBITRATION_EXPIRED")
    void memberAppealGuardAndExpiry() throws Exception {
        String token = token();
        JsonNode root = createApply(token, "{\"orderId\":" + ORDER_QUOTA_ID + ",\"orderItemId\":" + ITEM_Q
                + ",\"returnQuantity\":1,\"refundRequestNo\":\"REQ-APPEAL-1\",\"returnName\":\"IT\",\"returnPhone\":\"199000994801\"}");
        assertThat(root.path("code").asInt()).isEqualTo(200);
        long applyId = applyIdByRequestNo("REQ-APPEAL-1");
        // 未拒绝状态不允许申诉
        MvcResult pendingAppeal = mockMvc.perform(post("/returnApply/" + applyId + "/appeal")
                .header("Authorization", "Bearer " + token)).andReturn();
        JsonNode pendingBody = JSON.readTree(pendingAppeal.getResponse().getContentAsString());
        assertThat(pendingBody.path("code").asInt()).isNotEqualTo(200);
        assertThat(pendingBody.path("message").asText()).contains("RETURN_APPLY_STATUS_CONFLICT");

        MallMysqlContainer.update("UPDATE oms_order_return_apply SET status = 3, handle_time = NOW() WHERE id = " + applyId);
        MvcResult appeal = mockMvc.perform(post("/returnApply/" + applyId + "/appeal")
                .header("Authorization", "Bearer " + token)).andReturn();
        assertThat(JSON.readTree(appeal.getResponse().getContentAsString()).path("code").asInt()).isEqualTo(200);
        assertThat(MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM oms_order_return_apply WHERE id = " + applyId
                + " AND appeal_time IS NOT NULL")).isEqualTo(1L);
        // 幂等重复申诉
        MvcResult again = mockMvc.perform(post("/returnApply/" + applyId + "/appeal")
                .header("Authorization", "Bearer " + token)).andReturn();
        assertThat(JSON.readTree(again.getResponse().getContentAsString()).path("code").asInt()).isEqualTo(200);

        // 超过可配置时限（49h > 默认 48h）后申诉被拒
        MallMysqlContainer.update("UPDATE oms_order_return_apply SET status = 3, handle_time = DATE_SUB(NOW(), INTERVAL 49 HOUR), appeal_time = NULL WHERE id = " + applyId);
        MvcResult expired = mockMvc.perform(post("/returnApply/" + applyId + "/appeal")
                .header("Authorization", "Bearer " + token)).andReturn();
        JsonNode expiredBody = JSON.readTree(expired.getResponse().getContentAsString());
        assertThat(expiredBody.path("code").asInt()).isNotEqualTo(200);
        assertThat(expiredBody.path("message").asText()).contains("RETURN_APPLY_ARBITRATION_EXPIRED");
    }

    @Test
    @DisplayName("T11：同一售后单并发重复执行退款 → 只有抢到幂等号的一方调通道，最终只出一次钱")
    void concurrentRefundSameApplyCallsChannelOnce() throws Exception {
        String token = token();
        JsonNode root = createApply(token, "{\"orderId\":" + ORDER_QUOTA_ID + ",\"orderItemId\":" + ITEM_Q
                + ",\"returnQuantity\":1,\"refundRequestNo\":\"REQ-RACE\",\"returnName\":\"IT\",\"returnPhone\":\"199000994801\"}");
        assertThat(root.path("code").asInt()).isEqualTo(200);
        long applyId = applyIdByRequestNo("REQ-RACE");
        MallMysqlContainer.update(
                "UPDATE oms_order_return_apply SET status = 2, company_no = 'SFRACE' WHERE id = " + applyId);
        int callsBefore = channel.refundCalls();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger success = new AtomicInteger();
        AtomicInteger busy = new AtomicInteger();
        try {
            Future<?> f1 = pool.submit(() -> {
                try { start.await(); refundService.refund(applyId, "race-1"); success.incrementAndGet(); }
                catch (RuntimeException e) { if (String.valueOf(e.getMessage()).contains("正在处理中")) busy.incrementAndGet(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            Future<?> f2 = pool.submit(() -> {
                try { start.await(); refundService.refund(applyId, "race-2"); success.incrementAndGet(); }
                catch (RuntimeException e) { if (String.valueOf(e.getMessage()).contains("正在处理中")) busy.incrementAndGet(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            start.countDown();
            f1.get(30, TimeUnit.SECONDS);
            f2.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(success.get()).as("至少一方成功（或双方幂等返回）").isGreaterThanOrEqualTo(1);
        assertThat(success.get() + busy.get()).isEqualTo(2);
        assertThat(channel.refundCalls() - callsBefore).as("并发同售后单只允许调一次真实通道").isEqualTo(1);
        assertThat(MallMysqlContainer.scalarLong("SELECT refund_status FROM oms_order_return_apply WHERE id = " + applyId))
                .isEqualTo(1L);
    }
}
