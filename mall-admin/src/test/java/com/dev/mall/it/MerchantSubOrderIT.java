package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.crypto.digest.BCrypt;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B-MT4 商家子单接口（M4-01~M4-03，N16~N18）+ 平台代发货/后台详情子单装配。
 *
 * <p>关键断言：商家列表/详情只返回自己的子单；跨商家详情/发货一律 404 且数据不变；
 * 发货 CAS 1→2 只改当前子单，兄弟子单不变，父单状态按子单投影重算；重复发货 409 不覆盖物流号。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-mt4-admin-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
        "minio.bucketName=mall-it-mt4",
})
@AutoConfigureMockMvc
class MerchantSubOrderIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-mt4-admin-" + UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long MERCHANT_A = 993_121L;
    private static final long MERCHANT_B = 993_122L;
    private static final long USER_A = 993_221L;
    private static final long USER_B = 993_222L;
    private static final long MEMBER_ID = 993_831L;
    private static final long PARENT_ORDER = 993_521L;
    private static final long SUB_A = 993_621L;
    private static final long SUB_B = 993_622L;
    private static final long ITEM_A = 993_721L;
    private static final long ITEM_B = 993_722L;
    private static final long ADMIN_ID = 998_999_104L;

    private static final String USERNAME_A = "it_mt4_ma";
    private static final String USERNAME_B = "it_mt4_mb";
    private static final String PASSWORD_A = "it-mt4-a-pass";
    private static final String PASSWORD_B = "it-mt4-b-pass";

    @Autowired
    private MockMvc mockMvc;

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
                    + "(" + MERCHANT_A + ", 'IT-MT4-MA', 'IT-MT4 甲店', 1, NOW(), NOW()),"
                    + "(" + MERCHANT_B + ", 'IT-MT4-MB', 'IT-MT4 乙店', 1, NOW(), NOW())");
            s.execute("INSERT INTO ums_merchant_user (id, merchant_id, username, password, nick_name, role, status, create_time) VALUES "
                    + "(" + USER_A + ", " + MERCHANT_A + ", '" + USERNAME_A + "', '" + BCrypt.hashpw(PASSWORD_A, BCrypt.gensalt())
                    + "', 'MT4 A', 'OWNER', 1, NOW()),"
                    + "(" + USER_B + ", " + MERCHANT_B + ", '" + USERNAME_B + "', '" + BCrypt.hashpw(PASSWORD_B, BCrypt.gensalt())
                    + "', 'MT4 B', 'OWNER', 1, NOW())");
            s.execute("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type, source_type,"
                    + " total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone) VALUES ("
                    + PARENT_ORDER + ", " + MEMBER_ID + ", 'IT-MT4-ADMIN-993521', NOW(), 1, 2, 0, 1, 200.00, 200.00, 0, 0,"
                    + " 'IT 收件人', '199000993831')");
            s.execute("INSERT INTO oms_sub_order (id, parent_order_id, sub_order_sn, merchant_id, status, total_amount, pay_amount,"
                    + " freight_amount, promotion_amount, coupon_amount, integration_amount, discount_amount, refund_status, legacy,"
                    + " create_time, update_time) VALUES "
                    + "(" + SUB_A + ", " + PARENT_ORDER + ", 'IT-MT4-ADMIN-993521-0000000000000000993121', " + MERCHANT_A + ", 1, 100.00, 100.00, 0, 0, 0, 0, 0, 0, 0, NOW(), NOW()),"
                    + "(" + SUB_B + ", " + PARENT_ORDER + ", 'IT-MT4-ADMIN-993521-0000000000000000993122', " + MERCHANT_B + ", 1, 100.00, 100.00, 0, 0, 0, 0, 0, 0, 0, NOW(), NOW())");
            s.execute("INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_price, product_quantity, sub_order_id) VALUES "
                    + "(" + ITEM_A + ", " + PARENT_ORDER + ", 'IT-MT4-ADMIN-993521', 993311, 'IT-MT4 甲店商品', 100.00, 1, " + SUB_A + "),"
                    + "(" + ITEM_B + ", " + PARENT_ORDER + ", 'IT-MT4-ADMIN-993521', 993312, 'IT-MT4 乙店商品', 100.00, 1, " + SUB_B + ")");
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
            s.execute("DELETE FROM oms_sub_order WHERE parent_order_id = " + PARENT_ORDER);
            s.execute("DELETE FROM oms_order_item WHERE order_id = " + PARENT_ORDER);
            s.execute("DELETE FROM oms_order WHERE id = " + PARENT_ORDER);
            s.execute("DELETE FROM ums_merchant_user WHERE id IN (" + USER_A + "," + USER_B + ")");
            s.execute("DELETE FROM ums_merchant WHERE id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
        }
    }

    private String login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/merchant/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andReturn();
        assertThat(result.getResponse().getStatus()).as("merchant login %s", username).isEqualTo(200);
        return JSON.readTree(result.getResponse().getContentAsString()).get("data").get("token").asText();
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
    @DisplayName("N16/N17：商家列表/详情只返回自己的子单；查/改 B 子单 404 且 B 不变；platform 后台详情装配 subOrders")
    void merchantListAndDetailAreScopedAndAdminDetailIncludesSubOrders() throws Exception {
        String tokenA = login(USERNAME_A, PASSWORD_A);

        MvcResult list = mockMvc.perform(get("/merchant/sub-order/list")
                        .param("pageSize", "100").param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(list.getResponse().getStatus()).isEqualTo(200);
        JsonNode listRoot = JSON.readTree(list.getResponse().getContentAsString());
        assertThat(listRoot.path("code").asInt()).isEqualTo(200);
        JsonNode rows = listRoot.path("data").path("list");
        assertThat(rows.size()).isEqualTo(1);
        assertThat(rows.get(0).path("id").asLong()).isEqualTo(SUB_A);
        assertThat(rows.get(0).path("merchantId").asLong()).isEqualTo(MERCHANT_A);
        assertThat(rows.get(0).path("merchantName").asText()).isEqualTo("IT-MT4 甲店");

        // keyword 命中的父单号/子单号与状态筛选：只在自己的列表里收窄
        MvcResult keywordList = mockMvc.perform(get("/merchant/sub-order/list")
                        .param("keyword", "IT-MT4-ADMIN-993521")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(JSON.readTree(keywordList.getResponse().getContentAsString()).path("data").path("list").size()).isEqualTo(1);
        MvcResult shippedOnly = mockMvc.perform(get("/merchant/sub-order/list")
                        .param("status", "2").header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(JSON.readTree(shippedOnly.getResponse().getContentAsString()).path("data").path("list").size()).isZero();

        // A 读自己的详情：含明细
        MvcResult own = mockMvc.perform(get("/merchant/sub-order/" + SUB_A)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(own.getResponse().getStatus()).isEqualTo(200);
        JsonNode ownRoot = JSON.readTree(own.getResponse().getContentAsString());
        assertThat(ownRoot.path("code").asInt()).isEqualTo(200);
        assertThat(ownRoot.path("data").path("id").asLong()).isEqualTo(SUB_A);
        assertThat(ownRoot.path("data").path("items").size()).isEqualTo(1);
        assertThat(ownRoot.path("data").path("items").get(0).path("subOrderId").asLong()).isEqualTo(SUB_A);

        // A 读 B 的详情：404 且伪造 merchantId 查询参数无效
        MvcResult foreign = mockMvc.perform(get("/merchant/sub-order/" + SUB_B)
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(foreign.getResponse().getStatus()).isEqualTo(404);
        JsonNode foreignRoot = JSON.readTree(foreign.getResponse().getContentAsString());
        assertThat(foreignRoot.path("code").asInt()).isEqualTo(404);
        assertThat(foreignRoot.path("message").asText()).contains("MERCHANT_RESOURCE_NOT_FOUND");

        // 平台管理员订单详情返回子单嵌套（A4-01）：两条子单 + 各自明细
        String adminToken = StpUtil.createLoginSession(ADMIN_ID);
        MvcResult adminDetail = mockMvc.perform(get("/order/" + PARENT_ORDER)
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        JsonNode adminRoot = JSON.readTree(adminDetail.getResponse().getContentAsString());
        assertThat(adminRoot.path("code").asInt()).isEqualTo(200);
        assertThat(adminRoot.path("data").path("subOrders").size()).isEqualTo(2);
        assertThat(adminRoot.path("data").path("subOrders").get(0).path("items").size()).isEqualTo(1);
    }

    @Test
    @DisplayName("N18：A 给 B 子单发货 404 且 B 不变；A 给自己的子单发货只改 A、B 不变、父单按投影到 2；重复发货 409 不覆盖")
    void shipScopedToOwnSubOrderAndRecomputesParentStatus() throws Exception {
        String tokenA = login(USERNAME_A, PASSWORD_A);

        // A 试图给 B 子单发货：404，B 状态与物流字段不变
        MvcResult foreignShip = mockMvc.perform(post("/merchant/sub-order/" + SUB_B + "/ship")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deliveryCompany\":\"SF\",\"deliverySn\":\"FOREIGN-1\"}"))
                .andReturn();
        assertThat(foreignShip.getResponse().getStatus()).isEqualTo(404);
        JsonNode foreignRoot = JSON.readTree(foreignShip.getResponse().getContentAsString());
        assertThat(foreignRoot.path("code").asInt()).isEqualTo(404);
        assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + SUB_B)).isEqualTo(1);
        assertThat(scalarText("SELECT delivery_sn FROM oms_sub_order WHERE id=" + SUB_B)).isNull();

        // A 给自己的子单发货：CAS 1→2，B 不变，父单按 (2,1) 投影为 2
        MvcResult ship = mockMvc.perform(post("/merchant/sub-order/" + SUB_A + "/ship")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deliveryCompany\":\"SF\",\"deliverySn\":\"SFA001\"}"))
                .andReturn();
        assertThat(ship.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(ship.getResponse().getContentAsString()).path("code").asInt()).isEqualTo(200);
        assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + SUB_A)).isEqualTo(2);
        assertThat(scalarText("SELECT delivery_company FROM oms_sub_order WHERE id=" + SUB_A)).isEqualTo("SF");
        assertThat(scalarText("SELECT delivery_sn FROM oms_sub_order WHERE id=" + SUB_A)).isEqualTo("SFA001");
        assertThat(scalarLong("SELECT delivery_time IS NOT NULL FROM oms_sub_order WHERE id=" + SUB_A)).isEqualTo(1);
        assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + SUB_B)).isEqualTo(1);
        assertThat(scalarText("SELECT delivery_sn FROM oms_sub_order WHERE id=" + SUB_B)).isNull();
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + PARENT_ORDER)).isEqualTo(2);

        // 重复发货：409 且原物流号不被覆盖
        MvcResult repeat = mockMvc.perform(post("/merchant/sub-order/" + SUB_A + "/ship")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deliveryCompany\":\"YT\",\"deliverySn\":\"OVERWRITE-2\"}"))
                .andReturn();
        assertThat(repeat.getResponse().getStatus()).isEqualTo(409);
        JsonNode repeatRoot = JSON.readTree(repeat.getResponse().getContentAsString());
        assertThat(repeatRoot.path("code").asInt()).isEqualTo(409);
        assertThat(repeatRoot.path("message").asText()).contains("SUB_ORDER_STATUS_CONFLICT");
        assertThat(scalarText("SELECT delivery_company FROM oms_sub_order WHERE id=" + SUB_A)).isEqualTo("SF");
        assertThat(scalarText("SELECT delivery_sn FROM oms_sub_order WHERE id=" + SUB_A)).isEqualTo("SFA001");
        assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + SUB_A)).isEqualTo(2);

        // 平台管理员代发货 B 子单：不按商家过滤，B 也 1→2，父单仍 2（两子都 2）
        String adminToken = StpUtil.createLoginSession(ADMIN_ID);
        MvcResult platformShip = mockMvc.perform(post("/order/sub-order/" + SUB_B + "/ship")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deliveryCompany\":\"ZTO\",\"deliverySn\":\"ZTO003\"}"))
                .andReturn();
        assertThat(platformShip.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(platformShip.getResponse().getContentAsString()).path("code").asInt()).isEqualTo(200);
        assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + SUB_B)).isEqualTo(2);
        assertThat(scalarText("SELECT delivery_sn FROM oms_sub_order WHERE id=" + SUB_B)).isEqualTo("ZTO003");
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + PARENT_ORDER)).isEqualTo(2);
    }
}
