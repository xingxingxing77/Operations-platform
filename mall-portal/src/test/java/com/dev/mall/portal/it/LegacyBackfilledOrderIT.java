package com.dev.mall.portal.it;

import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.portal.payment.dao.PortalPaymentDao;
import com.dev.mall.portal.aftersale.dto.RefundContext;
import com.dev.mall.portal.payment.service.AlipayRefundService;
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
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B-MT8 存量回填后的兼容契约：存量订单挂上 {@code legacy=1} 子单、明细带 {@code sub_order_id} 后，
 * 旧路径仍按父单处理（D122：“legacy 子单及存量订单退款继续走旧父单路径”）。
 *
 * <p>覆盖三格：① 旧订单发起售后建档到旧路径（申请单不落 sub_order_id/merchant_id=0）；
 * ② 回填过 sub_order_id 的旧售后单，退款上下文仍按旧路（selectRefundContext.subOrderId=null）且能退成功；
 * ③ 旧订单仍有 legacy 子单时，父单级确认收货兼容分支不被“新子单请按子单确认收货”拦截。
 *
 * <p>夹具号段 992_7xx（避开其他 IT 的 990~996_xxx 段），@AfterEach 删净并断言 98 万以上无残留。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-mt8-placeholder-not-a-secret",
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
class LegacyBackfilledOrderIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-mt8-" + UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long MEMBER_ID = 992_701L;
    private static final String USERNAME = "it_mt8_user";
    private static final String PASSWORD = "it-mt8-" + Long.toHexString(System.nanoTime());

    private static final long ORDER_ID = 992_711L;
    private static final String ORDER_SN = "IT-MT8-992711";
    private static final long LEGACY_SUB = 992_721L;
    private static final long ITEM_ID = 992_731L;
    private static final long APPLY_ID = 992_741L;

    private static final long CONFIRM_ORDER_ID = 992_712L;
    private static final String CONFIRM_ORDER_SN = "IT-MT8-992712";
    private static final long CONFIRM_SUB = 992_722L;
    private static final long CONFIRM_ITEM_ID = 992_732L;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private AlipayRefundService refundService;
    @Autowired
    private PortalPaymentDao paymentDao;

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
                        + "', '" + USERNAME + "', '199000992701', 1, 1, 0, 0, NOW())",
                "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type, source_type,"
                        + " total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone, modify_time)"
                        + " VALUES (" + ORDER_ID + ", " + MEMBER_ID + ", '" + ORDER_SN + "', NOW(), 1, 2, 0, 1,"
                        + " 50.00, 50.00, 0, 0, 'IT 收件人', '199000992701', NOW()),"
                        + "(" + CONFIRM_ORDER_ID + ", " + MEMBER_ID + ", '" + CONFIRM_ORDER_SN + "', NOW(), 2, 2, 0, 1,"
                        + " 30.00, 30.00, 0, 0, 'IT 收件人', '199000992701', NOW())",
                "INSERT INTO oms_sub_order (id, parent_order_id, sub_order_sn, merchant_id, status, total_amount, pay_amount,"
                        + " freight_amount, promotion_amount, coupon_amount, integration_amount, discount_amount, refund_status,"
                        + " legacy, create_time, update_time) VALUES "
                        + "(" + LEGACY_SUB + ", " + ORDER_ID + ", 'L" + ORDER_ID + "', 0, 1, 50.00, 50.00, 0, 0, 0, 0, 0, 0, 1, NOW(), NOW()),"
                        + "(" + CONFIRM_SUB + ", " + CONFIRM_ORDER_ID + ", 'L" + CONFIRM_ORDER_ID + "', 0, 2, 30.00, 30.00, 0, 0, 0, 0, 0, 0, 1, NOW(), NOW())",
                "INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_attr, product_pic,"
                        + " product_price, product_quantity, real_amount, sub_order_id) VALUES "
                        + "(" + ITEM_ID + ", " + ORDER_ID + ", '" + ORDER_SN + "', 992341, '存量商品', '默认', '', 50.00, 1, 50.00, " + LEGACY_SUB + "),"
                        + "(" + CONFIRM_ITEM_ID + ", " + CONFIRM_ORDER_ID + ", '" + CONFIRM_ORDER_SN + "', 992342, '存量商品2', '默认', '', 30.00, 1, 30.00, " + CONFIRM_SUB + ")",
                "INSERT INTO oms_order_return_apply (id, order_id, order_sn, member_username, product_id, product_name,"
                        + " product_count, return_amount, status, company_no, sub_order_id, merchant_id, order_item_id,"
                        + " return_quantity, reason, create_time) VALUES "
                        + "(" + APPLY_ID + ", " + ORDER_ID + ", '" + ORDER_SN + "', '" + USERNAME + "', 992341, '存量商品',"
                        + " 1, 50.00, 2, 'SF992741', " + LEGACY_SUB + ", 0, " + ITEM_ID + ", 1, 'IT legacy apply', NOW())");
    }

    @AfterEach
    void clean() {
        MallMysqlContainer.update(
                "DELETE FROM oms_order_return_apply WHERE order_id IN (" + ORDER_ID + "," + CONFIRM_ORDER_ID + ")",
                "DELETE FROM oms_order_item WHERE order_id IN (" + ORDER_ID + "," + CONFIRM_ORDER_ID + ")",
                "DELETE FROM oms_sub_order WHERE parent_order_id IN (" + ORDER_ID + "," + CONFIRM_ORDER_ID + ")",
                "DELETE FROM oms_order WHERE id IN (" + ORDER_ID + "," + CONFIRM_ORDER_ID + ")",
                "DELETE FROM ums_member WHERE id = " + MEMBER_ID);
        assertThat(MallMysqlContainer.scalarString(
                "SELECT GROUP_CONCAT(id) FROM oms_order WHERE id >= 980000")).isNull();
        assertThat(MallMysqlContainer.scalarString(
                "SELECT GROUP_CONCAT(id) FROM oms_sub_order WHERE id >= 980000")).isNull();
    }

    private String token() throws Exception {
        String out = mockMvc.perform(post("/sso/login").param("username", USERNAME).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(out);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", out).isTrue();
        return m.group(1);
    }

    @Test
    @DisplayName("旧订单发起售后：明细带 legacy 子单 id 仍走旧父单路径（申请单 sub_order_id 为空、merchant_id=0）")
    void legacyOrderCreateApplyStaysOnOldParentPath() throws Exception {
        String token = token();
        MvcResult result = mockMvc.perform(post("/returnApply/create")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":" + ORDER_ID + ",\"orderItemId\":" + ITEM_ID
                                + ",\"returnQuantity\":1,\"refundRequestNo\":\"LEG-992711\","
                                + "\"returnName\":\"IT\",\"returnPhone\":\"199000992701\",\"reason\":\"legacy\"}"))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("HTTP 状态：%s", body).isEqualTo(200);
        JsonNode root = JSON.readTree(body);
        assertThat(root.path("code").asInt()).as("创建售后失败：%s", root).isEqualTo(200);

        assertThat(MallMysqlContainer.scalarString(
                "SELECT IFNULL(sub_order_id, 'NULL') FROM oms_order_return_apply WHERE refund_request_no = 'LEG-992711'"))
                .as("旧路径申请单不挂子单").isEqualTo("NULL");
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT merchant_id FROM oms_order_return_apply WHERE refund_request_no = 'LEG-992711'")).isZero();
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT order_item_id FROM oms_order_return_apply WHERE refund_request_no = 'LEG-992711'")).isEqualTo(ITEM_ID);
    }

    @Test
    @DisplayName("回填过 sub_order_id 的旧售后：退款上下文按旧路径（subOrderId=null）且退款成功不碰子单投影")
    void backfilledLegacyApplyRefundUsesOldPath() {
        RefundContext before = paymentDao.selectRefundContext(APPLY_ID);
        assertThat(before).isNotNull();
        assertThat(before.getSubOrderId()).as("legacy=1 子单必须让旧退款路径接手").isNull();

        RefundContext ctx = refundService.refund(APPLY_ID, "it-admin");
        assertThat(ctx.getRefundStatus()).isEqualTo(1);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT refund_status FROM oms_order_return_apply WHERE id = " + APPLY_ID)).isEqualTo(1);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT refund_status FROM oms_sub_order WHERE id = " + LEGACY_SUB))
                .as("旧路径不刷新 legacy 子单的退款项投影").isZero();
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT sub_order_id FROM oms_order_return_apply WHERE id = " + APPLY_ID))
                .as("回填的 sub_order_id 保留，不因退款被改动").isEqualTo(LEGACY_SUB);
    }

    @Test
    @DisplayName("旧订单有 legacy 子单时，父单级确认收货兼容分支仍放行")
    void legacyOrderParentConfirmReceiveStillAllowed() throws Exception {
        String token = token();
        MvcResult result = mockMvc.perform(post("/order/confirmReceiveOrder")
                        .header("Authorization", "Bearer " + token)
                        .param("orderId", String.valueOf(CONFIRM_ORDER_ID)))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("HTTP 状态：%s", body).isEqualTo(200);
        JsonNode root = JSON.readTree(body);
        assertThat(root.path("code").asInt()).as("确认收货被拒：%s", body).isEqualTo(200);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT status FROM oms_order WHERE id = " + CONFIRM_ORDER_ID)).isEqualTo(3L);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT confirm_status FROM oms_order WHERE id = " + CONFIRM_ORDER_ID)).isEqualTo(1L);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT status FROM oms_sub_order WHERE id = " + CONFIRM_SUB))
                .as("旧路径只改父单，不动 legacy 子单状态").isEqualTo(2L);
    }
}
