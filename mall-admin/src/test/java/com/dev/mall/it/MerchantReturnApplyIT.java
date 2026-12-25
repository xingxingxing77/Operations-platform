package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.order.dto.PortalRefundResult;
import com.dev.mall.admin.shared.client.PortalRefundClient;
import com.dev.mall.admin.merchant.account.security.StpMerchantUtil;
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
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B-MT5 商家售后接口 M5-01~M5-04 与平台 A5-01/A5-02：
 * 商家归属隔离（404 且不调退款通道）、合法来源状态更新、子单 refund_status 刷新、
 * 平台列表带新字段、仲裁仅允许已拒绝 + 已申诉 + 未超时。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-mt5-admin-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
        "minio.bucketName=mall-it-mt5",
})
@AutoConfigureMockMvc
class MerchantReturnApplyIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-mt5-admin-" + UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long MERCHANT_A = 994_121L;
    private static final long MERCHANT_B = 994_122L;
    private static final long USER_A = 994_221L;
    private static final long USER_B = 994_222L;
    private static final long MEMBER_ID = 994_831L;
    private static final long ORDER_ID = 994_521L;
    private static final long SUB_A = 994_621L;
    private static final long SUB_B = 994_622L;
    private static final long ITEM_A = 994_721L;
    private static final long ITEM_B = 994_722L;
    private static final long APPLY_A = 994_401L;
    private static final long APPLY_B = 994_402L;
    private static final long APPLY_ARB = 994_403L;
    private static final long APPLY_ARB_REJECT = 994_404L;
    private static final long APPLY_ARB_NO_APPEAL = 994_405L;
    private static final long APPLY_ARB_EXPIRED = 994_406L;
    private static final long ADMIN_ID = 998_999_105L;

    private static final String USERNAME_A = "it_mt5_ma";
    private static final String USERNAME_B = "it_mt5_mb";
    private static final String PASSWORD_A = "it-mt5-a-pass";
    private static final String PASSWORD_B = "it-mt5-b-pass";

    @Autowired
    private MockMvc mockMvc;
    @MockBean
    private PortalRefundClient portalRefundClient;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
        registry.add("minio.endpoint", AdminItMiddleware::minioEndpoint);
    }

    @BeforeEach
    void fixtures() throws Exception {
        removeFixtures();
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES "
                    + "(" + MERCHANT_A + ", 'IT-MT5-MA', 'IT-MT5 甲店', 1, NOW(), NOW()),"
                    + "(" + MERCHANT_B + ", 'IT-MT5-MB', 'IT-MT5 乙店', 1, NOW(), NOW())");
            s.execute("INSERT INTO ums_merchant_user (id, merchant_id, username, password, nick_name, role, status, create_time) VALUES "
                    + "(" + USER_A + ", " + MERCHANT_A + ", '" + USERNAME_A + "', '" + BCrypt.hashpw(PASSWORD_A, BCrypt.gensalt())
                    + "', 'MT5 A', 'OWNER', 1, NOW()),"
                    + "(" + USER_B + ", " + MERCHANT_B + ", '" + USERNAME_B + "', '" + BCrypt.hashpw(PASSWORD_B, BCrypt.gensalt())
                    + "', 'MT5 B', 'OWNER', 1, NOW())");
            s.execute("INSERT INTO ums_member (id, username, password, nickname, phone, status, member_level_id, growth, integration, create_time)"
                    + " VALUES (" + MEMBER_ID + ", 'it_mt5_member', 'x', 'mt5', '199000994831', 1, 1, 0, 0, NOW())");
            s.execute("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type, source_type,"
                    + " total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone) VALUES ("
                    + ORDER_ID + ", " + MEMBER_ID + ", 'IT-MT5-ADMIN-994521', NOW(), 1, 2, 0, 1, 200.00, 200.00, 0, 0,"
                    + " 'IT 收件人', '199000994831')");
            s.execute("INSERT INTO oms_sub_order (id, parent_order_id, sub_order_sn, merchant_id, status, total_amount, pay_amount,"
                    + " freight_amount, promotion_amount, coupon_amount, integration_amount, discount_amount, refund_status, legacy,"
                    + " create_time, update_time) VALUES "
                    + "(" + SUB_A + ", " + ORDER_ID + ", 'IT-MT5-ADMIN-994521-A', " + MERCHANT_A + ", 1, 100.00, 100.00, 0, 0, 0, 0, 0, 0, 0, NOW(), NOW()),"
                    + "(" + SUB_B + ", " + ORDER_ID + ", 'IT-MT5-ADMIN-994521-B', " + MERCHANT_B + ", 1, 100.00, 100.00, 0, 0, 0, 0, 0, 0, 0, NOW(), NOW())");
            s.execute("INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_attr, product_pic,"
                    + " product_price, product_quantity, real_amount, sub_order_id) VALUES "
                    + "(" + ITEM_A + ", " + ORDER_ID + ", 'IT-MT5-ADMIN-994521', 994321, 'MT5 商品A', '红', '', 100.00, 1, 100.00, " + SUB_A + "),"
                    + "(" + ITEM_B + ", " + ORDER_ID + ", 'IT-MT5-ADMIN-994521', 994322, 'MT5 商品B', '蓝', '', 100.00, 1, 100.00, " + SUB_B + ")");
            s.execute("INSERT INTO oms_order_return_apply (id, order_id, order_sn, create_time, member_username, status, product_name,"
                    + " product_count, return_amount, sub_order_id, merchant_id, order_item_id, return_quantity, refund_request_no,"
                    + " handle_time, appeal_time, reason) VALUES "
                    + "(" + APPLY_A + ", " + ORDER_ID + ", 'IT-MT5-ADMIN-994521', NOW(), 'it_mt5_member', 0, 'MT5 商品A', 1, 100.00, "
                    + SUB_A + ", " + MERCHANT_A + ", " + ITEM_A + ", 1, 'ARB-A', NULL, NULL, 'IT'),"
                    + "(" + APPLY_B + ", " + ORDER_ID + ", 'IT-MT5-ADMIN-994521', NOW(), 'it_mt5_member', 0, 'MT5 商品B', 1, 100.00, "
                    + SUB_B + ", " + MERCHANT_B + ", " + ITEM_B + ", 1, 'ARB-B', NULL, NULL, 'IT'),"
                    + "(" + APPLY_ARB + ", " + ORDER_ID + ", 'IT-MT5-ADMIN-994521', NOW(), 'it_mt5_member', 3, 'MT5 商品A', 1, 100.00, "
                    + SUB_A + ", " + MERCHANT_A + ", " + ITEM_A + ", 1, 'ARB-THROUGH', NOW(), NOW(), 'IT'),"
                    + "(" + APPLY_ARB_REJECT + ", " + ORDER_ID + ", 'IT-MT5-ADMIN-994521', NOW(), 'it_mt5_member', 3, 'MT5 商品A', 1, 100.00, "
                    + SUB_A + ", " + MERCHANT_A + ", " + ITEM_A + ", 1, 'ARB-REJECT', NOW(), NOW(), 'IT'),"
                    + "(" + APPLY_ARB_NO_APPEAL + ", " + ORDER_ID + ", 'IT-MT5-ADMIN-994521', NOW(), 'it_mt5_member', 3, 'MT5 商品A', 1, 100.00, "
                    + SUB_A + ", " + MERCHANT_A + ", " + ITEM_A + ", 1, 'ARB-NO-APPEAL', NOW(), NULL, 'IT'),"
                    + "(" + APPLY_ARB_EXPIRED + ", " + ORDER_ID + ", 'IT-MT5-ADMIN-994521', NOW(), 'it_mt5_member', 3, 'MT5 商品A', 1, 100.00, "
                    + SUB_A + ", " + MERCHANT_A + ", " + ITEM_A + ", 1, 'ARB-EXPIRED', NOW(), DATE_SUB(NOW(), INTERVAL 49 HOUR), 'IT')");
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        removeFixtures();
        StpMerchantUtil.logout(USER_A);
        StpMerchantUtil.logout(USER_B);
        StpUtil.logout(ADMIN_ID);
    }

    private static void removeFixtures() throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("DELETE FROM oms_order_return_apply WHERE id BETWEEN " + APPLY_A + " AND " + APPLY_ARB_EXPIRED);
            s.execute("DELETE FROM oms_order_item WHERE order_id = " + ORDER_ID);
            s.execute("DELETE FROM oms_sub_order WHERE parent_order_id = " + ORDER_ID);
            s.execute("DELETE FROM oms_order WHERE id = " + ORDER_ID);
            s.execute("DELETE FROM ums_member WHERE id = " + MEMBER_ID);
            s.execute("DELETE FROM ums_merchant_user WHERE id IN (" + USER_A + "," + USER_B + ")");
            s.execute("DELETE FROM ums_merchant WHERE id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
        }
    }

    private String loginMerchant(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/merchant/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return JSON.readTree(result.getResponse().getContentAsString()).path("data").path("token").asText();
    }

    private static long scalarLong(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String scalarText(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    @Test
    @DisplayName("M5-01~M5-03：商家只读/改自己的售后；跨商家详情/更新 404；更新后刷新子单 refund_status；平台列表带子单字段")
    void merchantScopeAndStatusProjection() throws Exception {
        String tokenA = loginMerchant(USERNAME_A, PASSWORD_A);

        MvcResult list = mockMvc.perform(get("/merchant/return-apply/list")
                        .param("pageSize", "100").param("pageNum", "1")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(list.getResponse().getStatus()).isEqualTo(200);
        JsonNode rows = JSON.readTree(list.getResponse().getContentAsString()).path("data").path("list");
        for (JsonNode row : rows) {
            assertThat(row.path("merchantId").asLong()).as("商家列表只能有当前商家").isEqualTo(MERCHANT_A);
        }
        assertThat(rows.toString()).contains("\"id\":" + APPLY_A).doesNotContain("\"id\":" + APPLY_B);
        assertThat(rows.toString()).contains("\"subOrderId\":" + SUB_A).contains("\"orderItemId\":" + ITEM_A)
                .contains("\"returnQuantity\":1");

        // 跨商家详情 404（HTTP 404 + body 404）
        MvcResult foreignDetail = mockMvc.perform(get("/merchant/return-apply/" + APPLY_B)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(foreignDetail.getResponse().getStatus()).isEqualTo(404);
        JsonNode foreignRoot = JSON.readTree(foreignDetail.getResponse().getContentAsString());
        assertThat(foreignRoot.path("code").asInt()).isEqualTo(404);
        assertThat(foreignRoot.path("message").asText()).contains("MERCHANT_RESOURCE_NOT_FOUND");

        // 自有详情
        MvcResult own = mockMvc.perform(get("/merchant/return-apply/" + APPLY_A)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        JsonNode ownRoot = JSON.readTree(own.getResponse().getContentAsString());
        assertThat(ownRoot.path("code").asInt()).isEqualTo(200);
        assertThat(ownRoot.path("data").path("subOrderId").asLong()).isEqualTo(SUB_A);
        assertThat(ownRoot.path("data").path("refundRequestNo").asText()).isEqualTo("ARB-A");

        // 更新自有 0→1：只改自己的，子单 refund_status 投影为 1（处理中）
        MvcResult update = mockMvc.perform(post("/merchant/return-apply/update/status/" + APPLY_A)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":1,\"handleMan\":\"merchantA\",\"handleNote\":\"ok\"}"))
                .andReturn();
        assertThat(update.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(update.getResponse().getContentAsString()).path("code").asInt()).isEqualTo(200);
        assertThat(scalarLong("SELECT status FROM oms_order_return_apply WHERE id = " + APPLY_A)).isEqualTo(1);
        assertThat(scalarText("SELECT handle_man FROM oms_order_return_apply WHERE id = " + APPLY_A)).isEqualTo("merchantA");
        assertThat(scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_A)).isEqualTo(1);
        assertThat(scalarLong("SELECT status FROM oms_order_return_apply WHERE id = " + APPLY_B)).isZero();

        // 跨商家更新 404 且 B 不变
        MvcResult foreignUpdate = mockMvc.perform(post("/merchant/return-apply/update/status/" + APPLY_B)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":1,\"handleMan\":\"hack\"}"))
                .andReturn();
        assertThat(foreignUpdate.getResponse().getStatus()).isEqualTo(404);
        assertThat(scalarLong("SELECT status FROM oms_order_return_apply WHERE id = " + APPLY_B)).isZero();
        assertThat(scalarText("SELECT handle_man FROM oms_order_return_apply WHERE id = " + APPLY_B)).isNull();

        // 非法来源状态（已拒绝 3 -> 1）条件更新 0 行：回 failed
        MvcResult illegal = mockMvc.perform(post("/merchant/return-apply/update/status/" + APPLY_ARB_NO_APPEAL)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":1,\"handleMan\":\"merchantA\"}"))
                .andReturn();
        assertThat(JSON.readTree(illegal.getResponse().getContentAsString()).path("code").asInt()).isNotEqualTo(200);
        assertThat(scalarLong("SELECT status FROM oms_order_return_apply WHERE id = " + APPLY_ARB_NO_APPEAL)).isEqualTo(3);

        // A5-01 平台列表带子单字段
        String adminToken = StpUtil.createLoginSession(ADMIN_ID);
        MvcResult platformList = mockMvc.perform(get("/returnApply/list?pageSize=100&pageNum=1")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        JsonNode platformRows = JSON.readTree(platformList.getResponse().getContentAsString()).path("data").path("list");
        assertThat(platformRows.toString()).contains("\"subOrderId\":" + SUB_A)
                .contains("\"merchantId\":" + MERCHANT_A)
                .contains("\"orderItemId\":" + ITEM_A)
                .contains("\"returnQuantity\":1")
                .contains("\"refundRequestNo\":\"ARB-A\"");

        // 平台审核买家 B 的售后 0→3：子单 refund_status 投影为 4（已拒绝）
        MvcResult platformReject = mockMvc.perform(post("/returnApply/update/status/" + APPLY_B)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":3,\"handleMan\":\"platform\",\"handleNote\":\"reject\"}"))
                .andReturn();
        assertThat(JSON.readTree(platformReject.getResponse().getContentAsString()).path("code").asInt()).isEqualTo(200);
        assertThat(scalarLong("SELECT refund_status FROM oms_sub_order WHERE id = " + SUB_B)).isEqualTo(4L);
    }

    @Test
    @DisplayName("M5-04：商家 A 退 B 的售后 404 且不调通道；退自己的售后经 Feign 转 portal")
    void merchantRefundOwnershipGate() throws Exception {
        String tokenA = loginMerchant(USERNAME_A, PASSWORD_A);

        MvcResult foreign = mockMvc.perform(post("/merchant/return-apply/" + APPLY_B + "/refund")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(foreign.getResponse().getStatus()).isEqualTo(404);
        assertThat(JSON.readTree(foreign.getResponse().getContentAsString()).path("code").asInt()).isEqualTo(404);
        verify(portalRefundClient, never()).refund(anyLong(), anyString());

        PortalRefundResult result = new PortalRefundResult();
        when(portalRefundClient.refund(APPLY_A, USERNAME_A)).thenReturn(CommonResult.success(result));
        MvcResult own = mockMvc.perform(post("/merchant/return-apply/" + APPLY_A + "/refund")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(own.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(own.getResponse().getContentAsString()).path("code").asInt()).isEqualTo(200);
        verify(portalRefundClient).refund(APPLY_A, USERNAME_A);
    }

    @Test
    @DisplayName("A5-02：平台仲裁仅允许已拒绝 + 已申诉 + 未超时；通过触发退款，驳回不调通道")
    void platformArbitrationGuards() throws Exception {
        String adminToken = StpUtil.createLoginSession(ADMIN_ID);

        // 未申诉 / 已超时 / 非拒绝态：拒绝
        MvcResult noAppeal = mockMvc.perform(post("/returnApply/" + APPLY_ARB_NO_APPEAL + "/arbitrate")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approve\":true,\"note\":\"x\"}"))
                .andReturn();
        assertThat(JSON.readTree(noAppeal.getResponse().getContentAsString()).path("message").asText())
                .contains("RETURN_APPLY_STATUS_CONFLICT");

        MvcResult expired = mockMvc.perform(post("/returnApply/" + APPLY_ARB_EXPIRED + "/arbitrate")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approve\":true}"))
                .andReturn();
        assertThat(JSON.readTree(expired.getResponse().getContentAsString()).path("message").asText())
                .contains("RETURN_APPLY_ARBITRATION_EXPIRED");

        MvcResult notRejected = mockMvc.perform(post("/returnApply/" + APPLY_A + "/arbitrate")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approve\":true}"))
                .andReturn();
        assertThat(JSON.readTree(notRejected.getResponse().getContentAsString()).path("message").asText())
                .contains("RETURN_APPLY_STATUS_CONFLICT");

        // 通过：状态落 2 + 仲裁结果 + 触发退款
        PortalRefundResult refundResult = new PortalRefundResult();
        when(portalRefundClient.refund(APPLY_ARB, "platform-arbitrate")).thenAnswer(invocation -> {
            // 远程调用必须能看到已提交的 status=2（否则 portal 会按「尚未处理完成」拒绝）
            assertThat(scalarLong("SELECT status FROM oms_order_return_apply WHERE id = " + APPLY_ARB))
                    .as("Feign 调 portal 前仲裁状态应已提交").isEqualTo(2);
            return CommonResult.success(refundResult);
        });
        MvcResult approve = mockMvc.perform(post("/returnApply/" + APPLY_ARB + "/arbitrate")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approve\":true,\"note\":\"支持会员\"}"))
                .andReturn();
        assertThat(JSON.readTree(approve.getResponse().getContentAsString()).path("code").asInt()).isEqualTo(200);
        assertThat(scalarLong("SELECT status FROM oms_order_return_apply WHERE id = " + APPLY_ARB)).isEqualTo(2);
        assertThat(scalarText("SELECT arbitrate_result FROM oms_order_return_apply WHERE id = " + APPLY_ARB)).isEqualTo("APPROVE");
        assertThat(scalarText("SELECT handle_man FROM oms_order_return_apply WHERE id = " + APPLY_ARB)).isEqualTo("platform-arbitrate");
        verify(portalRefundClient).refund(APPLY_ARB, "platform-arbitrate");

        // 驳回：状态仍 3 + REJECT，不调退款
        MvcResult reject = mockMvc.perform(post("/returnApply/" + APPLY_ARB_REJECT + "/arbitrate")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approve\":false,\"note\":\"维持拒绝\"}"))
                .andReturn();
        assertThat(JSON.readTree(reject.getResponse().getContentAsString()).path("code").asInt()).isEqualTo(200);
        assertThat(scalarLong("SELECT status FROM oms_order_return_apply WHERE id = " + APPLY_ARB_REJECT)).isEqualTo(3);
        assertThat(scalarText("SELECT arbitrate_result FROM oms_order_return_apply WHERE id = " + APPLY_ARB_REJECT)).isEqualTo("REJECT");
        verify(portalRefundClient, never()).refund(APPLY_ARB_REJECT, "platform-arbitrate");

        // 重复仲裁同一申请：409
        MvcResult again = mockMvc.perform(post("/returnApply/" + APPLY_ARB + "/arbitrate")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approve\":true}"))
                .andReturn();
        assertThat(JSON.readTree(again.getResponse().getContentAsString()).path("message").asText())
                .contains("RETURN_APPLY_STATUS_CONFLICT");
    }
}
