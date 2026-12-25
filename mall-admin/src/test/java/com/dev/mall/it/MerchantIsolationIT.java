package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.admin.shared.client.PortalRefundClient;
import com.dev.mall.admin.product.service.ProductIndexSyncService;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B-MT6 权限与数据隔离加固的集成判据（真 MySQL + Redis + MinIO，自起一次性容器）。
 *
 * <p>覆盖测试矩阵 I07/I09：
 * <ol>
 *   <li>接口清单 §2 商家面 22 条逐个用商家 A 令牌访问 B 的商品/子单/售后，逐条 404/403 且 B 数据不变
 *       （清单行数由测试现场解析，覆盖集合逐条核对，不按固定数字拍脑袋）；</li>
 *   <li>批量请求混入 A/B id 整批拒绝、查询参数/请求体伪造 merchantId 被忽略、搜索只返回自己、
 *       文件上传对象 key 固定当前商家前缀、异步 ES 刷新只针对当前商家商品、子单关联售后不越权；</li>
 *   <li>平台管理员全量可见；平台只读商家审计（谁/哪个商家/什么动作/对象 id）可查，商家令牌访问平台接口 403；</li>
 *   <li>商家面无批量导出接口（清单外路径 404），清单双向核对由 {@code MerchantScopeScanTest} 守。</li>
 * </ol>
 *
 * <p>夹具号段 990_5xx（避开既有 991/993~996/998/999 段），一次性容器内建/删净。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-mt6-admin-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
        "minio.bucketName=mall-it-mt6",
})
@AutoConfigureMockMvc
class MerchantIsolationIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-mt6-admin-" + UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long MERCHANT_A = 990_510L;
    private static final long MERCHANT_B = 990_511L;
    private static final long USER_A = 990_520L;
    private static final long USER_B = 990_521L;
    private static final long PRODUCT_A = 990_530L;
    private static final long PRODUCT_B = 990_531L;
    private static final long SKU_A = 990_540L;
    private static final long SKU_B = 990_541L;
    private static final long MEMBER_ID = 990_550L;
    private static final long ORDER_ID = 990_560L;
    private static final long SUB_A = 990_570L;
    private static final long SUB_B = 990_571L;
    private static final long ITEM_A = 990_580L;
    private static final long ITEM_B = 990_581L;
    private static final long APPLY_A = 990_590L;
    private static final long APPLY_B = 990_591L;
    private static final long MENU_MERCHANT = 990_595L;
    private static final long MENU_PLATFORM = 990_596L;
    private static final long WITHDRAWAL_A = 990_611L;
    private static final long WITHDRAWAL_B = 990_612L;
    private static final long STATEMENT_A = 990_621L;
    private static final long STATEMENT_B = 990_622L;
    private static final long INVOICE_A = 990_631L;
    private static final long INVOICE_B = 990_632L;
    private static final long ADMIN_ID = 998_999_106L;

    private static final String USERNAME_A = "it_mt6_a";
    private static final String USERNAME_B = "it_mt6_b";
    private static final String PASSWORD_A = "it-mt6-pass-a";
    private static final String PASSWORD_B = "it-mt6-pass-b";
    private static final String CREATE_A_SN = "IT-MT6-CREATE-A";
    private static final String REGISTER_USERNAME = "it_mt6_reg";

    private static final String INVENTORY_FILE =
            "docs/backend/merchant-endpoint-inventory.md";

    @Autowired
    private MockMvc mockMvc;
    @MockBean
    private PortalRefundClient portalRefundClient;
    @MockBean
    private ProductIndexSyncService productIndexSyncService;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
        registry.add("minio.endpoint", AdminItMiddleware::minioEndpoint);
    }

    @BeforeEach
    void fixtures() throws Exception {
        reset(portalRefundClient, productIndexSyncService);
        removeFixtures();
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES "
                    + "(" + MERCHANT_A + ", 'IT-MT6-A', 'IT-MT6 甲店', 1, NOW(), NOW()),"
                    + "(" + MERCHANT_B + ", 'IT-MT6-B', 'IT-MT6 乙店', 1, NOW(), NOW())");
            s.execute("INSERT INTO ums_merchant_user (id, merchant_id, username, password, nick_name, role, status, create_time) VALUES "
                    + "(" + USER_A + ", " + MERCHANT_A + ", '" + USERNAME_A + "', '" + BCrypt.hashpw(PASSWORD_A) + "', 'MT6 A', 'OWNER', 1, NOW()),"
                    + "(" + USER_B + ", " + MERCHANT_B + ", '" + USERNAME_B + "', '" + BCrypt.hashpw(PASSWORD_B) + "', 'MT6 B', 'OWNER', 1, NOW())");
            s.execute("INSERT INTO ums_menu (id, parent_id, title, level, sort, name, icon, hidden, realm) VALUES "
                    + "(" + MENU_MERCHANT + ", 0, 'IT MT6 商家菜单', 0, 1, 'merchantHome', 'home', 0, 'merchant'),"
                    + "(" + MENU_PLATFORM + ", 0, 'IT MT6 平台菜单', 0, 2, 'platformHome', 'home', 0, 'platform')");
            s.execute("INSERT INTO pms_product (id, name, product_sn, price, stock, delete_status, publish_status, sub_title, merchant_id) VALUES "
                    + "(" + PRODUCT_A + ", 'IT-MT6-A-商品', 'IT-MT6-A-990530', 10.00, 100, 0, 1, 'it mt6 a', " + MERCHANT_A + "),"
                    + "(" + PRODUCT_B + ", 'IT-MT6-B-商品', 'IT-MT6-B-990531', 30.00, 100, 0, 1, 'it mt6 b', " + MERCHANT_B + ")");
            s.execute("INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock) VALUES "
                    + "(" + SKU_A + ", " + PRODUCT_A + ", 'IT-MT6-SKU-A', 10.00, 10, 0),"
                    + "(" + SKU_B + ", " + PRODUCT_B + ", 'IT-MT6-SKU-B', 30.00, 10, 0)");
            s.execute("INSERT INTO ums_member (id, username, password, nickname, phone, status, member_level_id, growth, integration, create_time)"
                    + " VALUES (" + MEMBER_ID + ", 'it_mt6_member', 'x', 'mt6', '199000990550', 1, 1, 0, 0, NOW())");
            s.execute("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type, source_type,"
                    + " total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone) VALUES ("
                    + ORDER_ID + ", " + MEMBER_ID + ", 'IT-MT6-ADMIN-990560', NOW(), 1, 2, 0, 1, 200.00, 200.00, 0, 0,"
                    + " 'IT 收件人', '199000990550')");
            s.execute("INSERT INTO oms_sub_order (id, parent_order_id, sub_order_sn, merchant_id, status, total_amount, pay_amount,"
                    + " freight_amount, promotion_amount, coupon_amount, integration_amount, discount_amount, refund_status, legacy,"
                    + " create_time, update_time) VALUES "
                    + "(" + SUB_A + ", " + ORDER_ID + ", 'IT-MT6-990560-A', " + MERCHANT_A + ", 1, 100.00, 100.00, 0, 0, 0, 0, 0, 0, 0, NOW(), NOW()),"
                    + "(" + SUB_B + ", " + ORDER_ID + ", 'IT-MT6-990560-B', " + MERCHANT_B + ", 1, 100.00, 100.00, 0, 0, 0, 0, 0, 0, 0, NOW(), NOW())");
            s.execute("INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_attr, product_pic,"
                    + " product_price, product_quantity, real_amount, sub_order_id) VALUES "
                    + "(" + ITEM_A + ", " + ORDER_ID + ", 'IT-MT6-ADMIN-990560', " + PRODUCT_A + ", 'IT-MT6 A 商品', '红', '', 100.00, 1, 100.00, " + SUB_A + "),"
                    + "(" + ITEM_B + ", " + ORDER_ID + ", 'IT-MT6-ADMIN-990560', " + PRODUCT_B + ", 'IT-MT6 B 商品', '蓝', '', 100.00, 1, 100.00, " + SUB_B + ")");
            s.execute("INSERT INTO oms_order_return_apply (id, order_id, order_sn, create_time, member_username, status, product_name,"
                    + " product_count, return_amount, sub_order_id, merchant_id, order_item_id, return_quantity, refund_request_no,"
                    + " handle_time, appeal_time, reason) VALUES "
                    + "(" + APPLY_A + ", " + ORDER_ID + ", 'IT-MT6-ADMIN-990560', NOW(), 'it_mt6_member', 0, 'IT-MT6 A 商品', 1, 100.00, "
                    + SUB_A + ", " + MERCHANT_A + ", " + ITEM_A + ", 1, 'MT6-A', NULL, NULL, 'IT'),"
                    + "(" + APPLY_B + ", " + ORDER_ID + ", 'IT-MT6-ADMIN-990560', NOW(), 'it_mt6_member', 0, 'IT-MT6 B 商品', 1, 100.00, "
                    + SUB_B + ", " + MERCHANT_B + ", " + ITEM_B + ", 1, 'MT6-B', NULL, NULL, 'IT')");
            // B-MT9-3 结算/余额/提现夹具：A 可提现 95 冻结 5；B 可提现 40 冻结 10（各一张待审核提现）
            s.execute("INSERT INTO oms_settlement_config (id, default_commission_rate, default_service_fee_rate, "
                    + "min_withdrawal_amount, configured, settle_cursor, reversal_cursor, create_time, update_time) VALUES "
                    + "(1, 0.0500, 0.0200, 1.00, 1, 0, 0, NOW(), NOW())");
            s.execute("INSERT INTO oms_merchant_balance (merchant_id, available_amount, frozen_amount, total_settled_amount, "
                    + "total_reversed_amount, total_withdrawn_amount, create_time, update_time) VALUES "
                    + "(" + MERCHANT_A + ", 95.00, 5.00, 100.00, 0.00, 0.00, NOW(), NOW()),"
                    + "(" + MERCHANT_B + ", 40.00, 10.00, 50.00, 0.00, 0.00, NOW(), NOW())");
            s.execute("INSERT INTO oms_merchant_balance_ledger (merchant_id, entry_type, biz_no, withdrawal_id, amount, "
                    + "frozen_change, available_after, frozen_after, create_time) VALUES "
                    + "(" + MERCHANT_A + ", 'SETTLE', 'SEED-MT6-A', NULL, 100.00, 0.00, 100.00, 0.00, NOW()),"
                    + "(" + MERCHANT_A + ", 'WITHDRAW_APPLY', 'WITHDRAW_APPLY:" + WITHDRAWAL_A + "', " + WITHDRAWAL_A + ", -5.00, 5.00, 95.00, 5.00, NOW()),"
                    + "(" + MERCHANT_B + ", 'SETTLE', 'SEED-MT6-B', NULL, 50.00, 0.00, 50.00, 0.00, NOW()),"
                    + "(" + MERCHANT_B + ", 'WITHDRAW_APPLY', 'WITHDRAW_APPLY:" + WITHDRAWAL_B + "', " + WITHDRAWAL_B + ", -10.00, 10.00, 40.00, 10.00, NOW())");
            s.execute("INSERT INTO oms_merchant_settlement (sub_order_id, parent_order_id, merchant_id, merchant_gross_amount, "
                    + "goods_base_amount, commission_rate, commission_amount, service_fee_rate, service_fee_amount, settled_amount, "
                    + "reversed_gross_amount, reversed_commission_amount, reversed_service_fee_amount, reversed_net_amount, status, "
                    + "settled_at, create_time, update_time) VALUES "
                    + "(" + SUB_A + ", " + ORDER_ID + ", " + MERCHANT_A + ", 100.00, 100.00, 0.0500, 5.00, 0.0200, 2.00, 93.00, "
                    + "0, 0, 0, 0, 1, NOW(), NOW(), NOW()),"
                    + "(" + SUB_B + ", " + ORDER_ID + ", " + MERCHANT_B + ", 50.00, 50.00, 0.0500, 2.50, 0.0200, 1.00, 46.50, "
                    + "0, 0, 0, 0, 1, NOW(), NOW(), NOW())");
            s.execute("INSERT INTO oms_merchant_withdrawal (id, withdrawal_no, merchant_id, amount, status, request_no, "
                    + "apply_remark, create_time, update_time) VALUES "
                    + "(" + WITHDRAWAL_A + ", 'WDMT6A', " + MERCHANT_A + ", 5.00, 0, 'MT6-WA', 'IT', NOW(), NOW()),"
                    + "(" + WITHDRAWAL_B + ", 'WDMT6B', " + MERCHANT_B + ", 10.00, 0, 'MT6-WB', 'IT', NOW(), NOW())");
            // B-MT9-4 月结单/发票夹具：A/B 各一张月结单与一张待开票申请（A 的净服务费 10，可申请开票）
            s.execute("INSERT INTO oms_merchant_statement (id, merchant_id, statement_month, opening_available, opening_frozen, "
                    + "settled_gross, settled_commission, settled_service_fee, settled_net, refund_reversal_gross, "
                    + "refund_reversal_commission, refund_reversal_service_fee, refund_reversal_net, withdrawal_amount, "
                    + "withdrawal_count, net_service_charge, closing_available, closing_frozen, generated_at, create_time, update_time) VALUES "
                    + "(" + STATEMENT_A + ", " + MERCHANT_A + ", '2026-11', 0, 0, 220.00, 12.00, 8.00, 200.00, "
                    + "60.00, 6.00, 4.00, 50.00, 0.00, 0, 10.00, 200.00, 0, NOW(), NOW(), NOW()),"
                    + "(" + STATEMENT_B + ", " + MERCHANT_B + ", '2026-11', 0, 0, 220.00, 12.00, 8.00, 200.00, "
                    + "60.00, 6.00, 4.00, 50.00, 0.00, 0, 10.00, 200.00, 0, NOW(), NOW(), NOW())");
            s.execute("INSERT INTO oms_merchant_invoice (id, invoice_no, merchant_id, statement_id, statement_month, "
                    + "invoice_type, amount, title, status, apply_time, create_time, update_time) VALUES "
                    + "(" + INVOICE_A + ", 'INVMT6A', " + MERCHANT_A + ", " + STATEMENT_A + ", '2026-11', "
                    + "'COMMISSION_SERVICE_FEE', 10.00, 'IT 甲店', 0, NOW(), NOW(), NOW()),"
                    + "(" + INVOICE_B + ", 'INVMT6B', " + MERCHANT_B + ", " + STATEMENT_B + ", '2026-11', "
                    + "'COMMISSION_SERVICE_FEE', 10.00, 'IT 乙店', 0, NOW(), NOW(), NOW())");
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
            s.execute("DELETE FROM ums_merchant_audit_log WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_invoice WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_statement WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_balance_ledger WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_settlement_adjust WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_settlement WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_withdrawal WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_balance WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_rate_log WHERE merchant_id IN (0," + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_settlement_config WHERE id=1");
            s.execute("DELETE FROM oms_order_return_apply WHERE id IN (" + APPLY_A + "," + APPLY_B + ")");
            s.execute("DELETE FROM oms_order_item WHERE order_id = " + ORDER_ID);
            s.execute("DELETE FROM oms_sub_order WHERE parent_order_id = " + ORDER_ID);
            s.execute("DELETE FROM oms_order WHERE id = " + ORDER_ID);
            s.execute("DELETE FROM ums_member WHERE id = " + MEMBER_ID);
            s.execute("DELETE FROM pms_sku_stock WHERE id IN (" + SKU_A + "," + SKU_B + ")");
            s.execute("DELETE FROM pms_product WHERE id IN (" + PRODUCT_A + "," + PRODUCT_B + ")");
            s.execute("DELETE FROM pms_product WHERE product_sn = '" + CREATE_A_SN + "'");
            s.execute("DELETE FROM ums_merchant_user WHERE id IN (" + USER_A + "," + USER_B + ")");
            s.execute("DELETE FROM ums_merchant_user WHERE username = '" + REGISTER_USERNAME + "'");
            s.execute("DELETE FROM ums_menu WHERE id IN (" + MENU_MERCHANT + "," + MENU_PLATFORM + ")");
            s.execute("DELETE FROM ums_merchant WHERE name = 'IT-MT6 注册商家'");
            s.execute("DELETE FROM ums_merchant WHERE id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
        }
    }

    // ---------------- 清单全部商家接口逐个跨商家负向 ----------------

    @Test
    @DisplayName("清单 §2 商家面 35 条全量逐条负向：A 令牌访问 B 的商品/子单/售后/结算/月结单/发票一律 404/403 且 B 数据不变")
    void everyInventoryMerchantEndpointIsCrossMerchantScoped() throws Exception {
        Set<String> covered = new LinkedHashSet<>();
        String tokenA = login(USERNAME_A, PASSWORD_A);
        String tokenB = login(USERNAME_B, PASSWORD_B);

        // M1-01 登录：body 伪造 merchantId=B 被忽略，只返回账号所属商家 A
        MvcResult login = mockMvc.perform(post("/merchant/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + USERNAME_A + "\",\"password\":\"" + PASSWORD_A
                                + "\",\"merchantId\":" + MERCHANT_B + "}"))
                .andReturn();
        assertThat(login.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(login.getResponse().getContentAsString()).get("data").get("merchantId").asLong())
                .isEqualTo(MERCHANT_A);
        covered.add("POST /merchant/login");

        // M1-05 注册（注册即登录）：公开口直接签发商家令牌；用后立即登出并清理
        MvcResult register = mockMvc.perform(post("/merchant/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"IT-MT6 注册商家\",\"contactName\":\"注册联系人\","
                                + "\"contactPhone\":\"13800000009\",\"username\":\"" + REGISTER_USERNAME + "\","
                                + "\"password\":\"" + PASSWORD_A + "\"}"))
                .andReturn();
        assertThat(register.getResponse().getStatus()).isEqualTo(200);
        JsonNode registerData = JSON.readTree(register.getResponse().getContentAsString()).get("data");
        String registerToken = registerData.get("token").asText();
        assertThat(registerToken).isNotBlank();
        assertThat(registerData.get("role").asText()).isEqualTo("OWNER");
        covered.add("POST /merchant/register");
        MvcResult registerLogout = mockMvc.perform(post("/merchant/logout")
                        .header("Authorization", "Bearer " + registerToken))
                .andReturn();
        assertThat(registerLogout.getResponse().getStatus()).isEqualTo(200);

        // M1-02 登出：无令牌 401
        MvcResult logoutAnonymous = mockMvc.perform(post("/merchant/logout")).andReturn();
        assertThat(logoutAnonymous.getResponse().getStatus()).isEqualTo(401);
        covered.add("POST /merchant/logout");

        // M1-03 profile：query 自报 merchantId=B 被忽略，只返回 A
        MvcResult profile = mockMvc.perform(get("/merchant/profile")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(profile.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(profile.getResponse().getContentAsString()).get("data").get("merchantId").asLong())
                .isEqualTo(MERCHANT_A);
        covered.add("GET /merchant/profile");

        // M1-04 menus：只返回 realm=merchant 的菜单，不返回平台菜单
        MvcResult menus = mockMvc.perform(get("/merchant/menus")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(menus.getResponse().getStatus()).isEqualTo(200);
        List<Long> menuIds = ids(JSON.readTree(menus.getResponse().getContentAsString()).get("data"), "id");
        assertThat(menuIds).contains(MENU_MERCHANT).doesNotContain(MENU_PLATFORM);
        covered.add("GET /merchant/menus");

        // M2-01 商品列表：query merchantId=B 忽略，列表全是 A 的商品
        MvcResult productList = mockMvc.perform(get("/merchant/product/list")
                        .param("pageSize", "50")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(productList.getResponse().getStatus()).isEqualTo(200);
        JsonNode productRows = JSON.readTree(productList.getResponse().getContentAsString()).get("data").get("list");
        List<Long> productIds = ids(productRows, "id");
        assertThat(productIds).contains(PRODUCT_A).doesNotContain(PRODUCT_B);
        for (JsonNode row : productRows) {
            assertThat(row.get("merchantId").asLong()).isEqualTo(MERCHANT_A);
        }
        covered.add("GET /merchant/product/list");

        // M2-02 商品编辑信息：A 读 B 的商品 404 且不返回数据；读自己的 200
        MvcResult otherInfo = mockMvc.perform(get("/merchant/product/updateInfo/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherInfo.getResponse().getStatus()).isEqualTo(404);
        assertThat(otherInfo.getResponse().getContentAsString()).contains("MERCHANT_RESOURCE_NOT_FOUND");
        MvcResult ownInfo = mockMvc.perform(get("/merchant/product/updateInfo/" + PRODUCT_A)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(ownInfo.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(ownInfo.getResponse().getContentAsString()).get("data").get("merchantId").asLong())
                .isEqualTo(MERCHANT_A);
        covered.add("GET /merchant/product/updateInfo/{id}");

        // M2-03 创建商品：body 伪造 merchantId=B 被忽略，落库归属 A
        MvcResult create = mockMvc.perform(post("/merchant/product/create")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + CREATE_A_SN + "\",\"productSn\":\"" + CREATE_A_SN
                                + "\",\"price\":12.34,\"stock\":5,\"publishStatus\":0,\"deleteStatus\":0,\"merchantId\":"
                                + MERCHANT_B + "}"))
                .andReturn();
        assertThat(create.getResponse().getStatus()).isEqualTo(200);
        assertThat(scalarLong("SELECT merchant_id FROM pms_product WHERE product_sn='" + CREATE_A_SN + "'"))
                .isEqualTo(MERCHANT_A);
        covered.add("POST /merchant/product/create");

        // M2-04 更新商品：A 改 B 404 且 B 不变；A 试图改归属被拒 403；A 改自己 200
        MvcResult otherUpdate = mockMvc.perform(post("/merchant/product/update/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"HACKED\"}"))
                .andReturn();
        assertThat(otherUpdate.getResponse().getStatus()).isEqualTo(404);
        assertThat(text("SELECT name FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo("IT-MT6-B-商品");
        MvcResult changeOwner = mockMvc.perform(post("/merchant/product/update/" + PRODUCT_A)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchantId\":" + MERCHANT_B + "}"))
                .andReturn();
        assertThat(changeOwner.getResponse().getStatus()).isEqualTo(403);
        assertThat(changeOwner.getResponse().getContentAsString()).contains("MERCHANT_FORBIDDEN");
        assertThat(scalarLong("SELECT merchant_id FROM pms_product WHERE id=" + PRODUCT_A)).isEqualTo(MERCHANT_A);
        MvcResult ownUpdate = mockMvc.perform(post("/merchant/product/update/" + PRODUCT_A)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"IT-MT6-A-新名\"}"))
                .andReturn();
        assertThat(ownUpdate.getResponse().getStatus()).isEqualTo(200);
        assertThat(text("SELECT name FROM pms_product WHERE id=" + PRODUCT_A)).isEqualTo("IT-MT6-A-新名");
        covered.add("POST /merchant/product/update/{id}");

        // M2-05 批量上下架：ids 混入 A/B 整批 404，两行都不变（批量请求混入 A/B id 用例）
        MvcResult mixedPublish = mockMvc.perform(post("/merchant/product/update/publishStatus")
                        .header("Authorization", "Bearer " + tokenA)
                        .param("ids", PRODUCT_A + "," + PRODUCT_B)
                        .param("publishStatus", "0"))
                .andReturn();
        assertThat(mixedPublish.getResponse().getStatus()).isEqualTo(404);
        assertThat(scalarLong("SELECT publish_status FROM pms_product WHERE id=" + PRODUCT_A)).isEqualTo(1L);
        assertThat(scalarLong("SELECT publish_status FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo(1L);
        covered.add("POST /merchant/product/update/publishStatus");

        // M2-06 批量删除：A 删 B 404 且 B 不变
        MvcResult otherDelete = mockMvc.perform(post("/merchant/product/update/deleteStatus")
                        .header("Authorization", "Bearer " + tokenA)
                        .param("ids", String.valueOf(PRODUCT_B))
                        .param("deleteStatus", "1"))
                .andReturn();
        assertThat(otherDelete.getResponse().getStatus()).isEqualTo(404);
        assertThat(scalarLong("SELECT delete_status FROM pms_product WHERE id=" + PRODUCT_B)).isEqualTo(0L);
        covered.add("POST /merchant/product/update/deleteStatus");

        // M2-07 简表：结果不含 B 的商品（搜索关键字指向 B 名也不返回 B）
        MvcResult simple = mockMvc.perform(get("/merchant/product/simpleList")
                        .param("keyword", "IT-MT6-B")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(simple.getResponse().getStatus()).isEqualTo(200);
        assertThat(ids(JSON.readTree(simple.getResponse().getContentAsString()).get("data"), "id"))
                .doesNotContain(PRODUCT_B);
        covered.add("GET /merchant/product/simpleList");

        // M2-08 SKU 查询：A 用 B 的 pid 404
        MvcResult otherSkuList = mockMvc.perform(get("/merchant/sku/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherSkuList.getResponse().getStatus()).isEqualTo(404);
        covered.add("GET /merchant/sku/{pid}");

        // M2-09 SKU 改量：A 改 B 的 SKU 404 且 B 库存不变
        MvcResult otherSkuUpdate = mockMvc.perform(post("/merchant/sku/update/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"id\":" + SKU_B + ",\"skuCode\":\"IT-MT6-SKU-B\",\"price\":99.00,\"stock\":99}]"))
                .andReturn();
        assertThat(otherSkuUpdate.getResponse().getStatus()).isEqualTo(404);
        assertThat(scalarLong("SELECT stock FROM pms_sku_stock WHERE id=" + SKU_B)).isEqualTo(10L);
        covered.add("POST /merchant/sku/update/{pid}");

        // M2-10 SKU 删除：A 删 B 的 SKU 404 且 B 的 SKU 仍在
        MvcResult otherSkuDelete = mockMvc.perform(delete("/merchant/sku/delete/" + PRODUCT_B + "/" + SKU_B)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherSkuDelete.getResponse().getStatus()).isEqualTo(404);
        assertThat(scalarLong("SELECT COUNT(*) FROM pms_sku_stock WHERE id=" + SKU_B)).isEqualTo(1L);
        covered.add("DELETE /merchant/sku/delete/{pid}/{skuId}");

        // M2-11 文件上传：匿名 401；A 上传对象 key 固定带 A 前缀，query 伪造 merchantId=B 不生效
        byte[] probe = probePng();
        MvcResult anonymousUpload = mockMvc.perform(multipart("/merchant/minio/upload")
                        .file(new MockMultipartFile("file", "mt6-probe.png", "text/plain", probe)))
                .andReturn();
        assertThat(anonymousUpload.getResponse().getStatus()).isEqualTo(401);
        MvcResult upload = mockMvc.perform(multipart("/merchant/minio/upload")
                        .file(new MockMultipartFile("file", "mt6-probe.png", "text/plain", probe))
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(upload.getResponse().getStatus()).isEqualTo(200);
        String uploadUrl = JSON.readTree(upload.getResponse().getContentAsString())
                .get("data").get("url").asText();
        assertThat(uploadUrl).contains("/mall-it-mt6/merchant/" + MERCHANT_A + "/");
        covered.add("POST /merchant/minio/upload");

        // M4-01 子单列表：A 列表不含 B 子单；query merchantId=B 忽略
        MvcResult subList = mockMvc.perform(get("/merchant/sub-order/list")
                        .param("pageSize", "50")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(subList.getResponse().getStatus()).isEqualTo(200);
        JsonNode subRows = JSON.readTree(subList.getResponse().getContentAsString()).get("data").get("list");
        List<Long> subIds = ids(subRows, "id");
        assertThat(subIds).contains(SUB_A).doesNotContain(SUB_B);
        for (JsonNode row : subRows) {
            assertThat(row.get("merchantId").asLong()).isEqualTo(MERCHANT_A);
        }
        covered.add("GET /merchant/sub-order/list");

        // M4-02 子单详情：A 查 B 子单 404
        MvcResult otherSubDetail = mockMvc.perform(get("/merchant/sub-order/" + SUB_B)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherSubDetail.getResponse().getStatus()).isEqualTo(404);
        covered.add("GET /merchant/sub-order/{id}");

        // M4-03 发货：A 给 B 子单发货 404 且 B 状态/物流不变
        MvcResult otherShip = mockMvc.perform(post("/merchant/sub-order/" + SUB_B + "/ship")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deliveryCompany\":\"SF\",\"deliverySn\":\"IT-MT6-SF-001\"}"))
                .andReturn();
        assertThat(otherShip.getResponse().getStatus()).isEqualTo(404);
        assertThat(scalarLong("SELECT status FROM oms_sub_order WHERE id=" + SUB_B)).isEqualTo(1L);
        assertThat(text("SELECT delivery_sn FROM oms_sub_order WHERE id=" + SUB_B)).isNull();
        covered.add("POST /merchant/sub-order/{id}/ship");

        // M5-01 售后列表：A 列表不含 B 售后；query merchantId=B 忽略
        MvcResult applyList = mockMvc.perform(get("/merchant/return-apply/list")
                        .param("pageSize", "50")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(applyList.getResponse().getStatus()).isEqualTo(200);
        JsonNode applyRows = JSON.readTree(applyList.getResponse().getContentAsString()).get("data").get("list");
        List<Long> applyIds = ids(applyRows, "id");
        assertThat(applyIds).contains(APPLY_A).doesNotContain(APPLY_B);
        covered.add("GET /merchant/return-apply/list");

        // M5-02 售后详情：A 查 B 售后 404
        MvcResult otherApplyDetail = mockMvc.perform(get("/merchant/return-apply/" + APPLY_B)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherApplyDetail.getResponse().getStatus()).isEqualTo(404);
        covered.add("GET /merchant/return-apply/{id}");

        // M5-03 售后状态更新：A 操作 B 售后 404 且 B 状态不变（子单关联售后不越权）
        MvcResult otherApplyUpdate = mockMvc.perform(post("/merchant/return-apply/update/status/" + APPLY_B)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":1}"))
                .andReturn();
        assertThat(otherApplyUpdate.getResponse().getStatus()).isEqualTo(404);
        assertThat(scalarLong("SELECT status FROM oms_order_return_apply WHERE id=" + APPLY_B)).isEqualTo(0L);
        covered.add("POST /merchant/return-apply/update/status/{id}");

        // M5-04 售后退款：A 退 B 的售后 404 且不调退款通道
        MvcResult otherRefund = mockMvc.perform(post("/merchant/return-apply/" + APPLY_B + "/refund")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherRefund.getResponse().getStatus()).isEqualTo(404);
        verify(portalRefundClient, never()).refund(anyLong(), anyString());
        covered.add("POST /merchant/return-apply/{id}/refund");

        // M9-01 余额：query 自报 merchantId=B 被忽略，只返回 A
        MvcResult settlementBalance = mockMvc.perform(get("/merchant/settlement/balance")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(settlementBalance.getResponse().getStatus()).isEqualTo(200);
        JsonNode balanceData = JSON.readTree(settlementBalance.getResponse().getContentAsString()).get("data");
        assertThat(balanceData.get("merchantId").asLong()).isEqualTo(MERCHANT_A);
        assertThat(balanceData.get("availableAmount").decimalValue()).isEqualByComparingTo("95.00");
        covered.add("GET /merchant/settlement/balance");

        // M9-02 流水：A 只看到自己的账本行
        MvcResult settlementLedger = mockMvc.perform(get("/merchant/settlement/ledger")
                        .param("pageSize", "50")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(settlementLedger.getResponse().getStatus()).isEqualTo(200);
        JsonNode ledgerRows = JSON.readTree(settlementLedger.getResponse().getContentAsString()).get("data").get("list");
        boolean seedA = false;
        for (JsonNode row : ledgerRows) {
            assertThat(row.get("merchantId").asLong()).isEqualTo(MERCHANT_A);
            assertThat(row.get("bizNo").asText()).isNotEqualTo("SEED-MT6-B");
            if ("SEED-MT6-A".equals(row.get("bizNo").asText())) {
                seedA = true;
            }
        }
        assertThat(seedA).isTrue();
        covered.add("GET /merchant/settlement/ledger");

        // M9-03 结算记录：A 列表只有自己；查 B 的 subOrderId 查不到
        MvcResult settlementList = mockMvc.perform(get("/merchant/settlement/settlements")
                        .param("pageSize", "50")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(settlementList.getResponse().getStatus()).isEqualTo(200);
        JsonNode settlementRows = JSON.readTree(settlementList.getResponse().getContentAsString()).get("data").get("list");
        assertThat(settlementRows.size()).isEqualTo(1);
        assertThat(settlementRows.get(0).get("subOrderId").asLong()).isEqualTo(SUB_A);
        MvcResult settlementQueryB = mockMvc.perform(get("/merchant/settlement/settlements")
                        .param("subOrderId", String.valueOf(SUB_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(JSON.readTree(settlementQueryB.getResponse().getContentAsString()).get("data").get("total").asLong())
                .isZero();
        covered.add("GET /merchant/settlement/settlements");

        // M9-04 申请提现：body 伪造 merchantId=B 仍只冻 A 的余额（B 余额不变）
        MvcResult withdrawalApply = mockMvc.perform(post("/merchant/settlement/withdrawal/apply")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":5.00,\"requestNo\":\"MT6-REQ-A\",\"merchantId\":" + MERCHANT_B + "}"))
                .andReturn();
        assertThat(withdrawalApply.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(withdrawalApply.getResponse().getContentAsString()).get("data").get("merchantId").asLong())
                .isEqualTo(MERCHANT_A);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_withdrawal WHERE merchant_id=" + MERCHANT_A)).isEqualTo(2L);
        assertThat(text("SELECT CONCAT(available_amount,'/',frozen_amount) FROM oms_merchant_balance WHERE merchant_id=" + MERCHANT_A))
                .isEqualTo("90.00/10.00");
        assertThat(text("SELECT CONCAT(available_amount,'/',frozen_amount) FROM oms_merchant_balance WHERE merchant_id=" + MERCHANT_B))
                .isEqualTo("40.00/10.00");
        covered.add("POST /merchant/settlement/withdrawal/apply");

        // M9-05 提现列表：A 列表含自己的待审核单，不含 B 的单
        MvcResult withdrawalList = mockMvc.perform(get("/merchant/settlement/withdrawal/list")
                        .param("pageSize", "50")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(withdrawalList.getResponse().getStatus()).isEqualTo(200);
        List<Long> withdrawalIds = ids(JSON.readTree(withdrawalList.getResponse().getContentAsString()).get("data").get("list"), "id");
        assertThat(withdrawalIds).contains(WITHDRAWAL_A).doesNotContain(WITHDRAWAL_B);
        covered.add("GET /merchant/settlement/withdrawal/list");

        // M9-06 提现详情：A 查 B 提现 404
        MvcResult otherWithdrawalDetail = mockMvc.perform(get("/merchant/settlement/withdrawal/" + WITHDRAWAL_B)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherWithdrawalDetail.getResponse().getStatus()).isEqualTo(404);
        covered.add("GET /merchant/settlement/withdrawal/{id}");

        // M9-07 取消提现：A 取消 B 提现 404 且 B 状态/余额不变
        MvcResult otherWithdrawalCancel = mockMvc.perform(post("/merchant/settlement/withdrawal/" + WITHDRAWAL_B + "/cancel")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherWithdrawalCancel.getResponse().getStatus()).isEqualTo(404);
        assertThat(scalarLong("SELECT status FROM oms_merchant_withdrawal WHERE id=" + WITHDRAWAL_B)).isZero();
        assertThat(text("SELECT CONCAT(available_amount,'/',frozen_amount) FROM oms_merchant_balance WHERE merchant_id=" + MERCHANT_B))
                .isEqualTo("40.00/10.00");
        covered.add("POST /merchant/settlement/withdrawal/{id}/cancel");

        // M9-08 月结单列表：A 列表只有自己的月结单
        MvcResult statementList = mockMvc.perform(get("/merchant/settlement/statement/list")
                        .param("pageSize", "50")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(statementList.getResponse().getStatus()).isEqualTo(200);
        List<Long> statementIds = ids(JSON.readTree(statementList.getResponse().getContentAsString())
                .get("data").get("list"), "id");
        assertThat(statementIds).contains(STATEMENT_A).doesNotContain(STATEMENT_B);
        covered.add("GET /merchant/settlement/statement/list");

        // M9-09 月结单详情：A 查 B 月结单 404
        MvcResult otherStatementDetail = mockMvc.perform(get("/merchant/settlement/statement/" + STATEMENT_B)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherStatementDetail.getResponse().getStatus()).isEqualTo(404);
        covered.add("GET /merchant/settlement/statement/{id}");

        // M9-10 申请开票：A 用 B 的 statementId 404 且不落新发票
        MvcResult otherStatementApply = mockMvc.perform(post("/merchant/settlement/invoice/apply")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"statementId\":" + STATEMENT_B + ",\"title\":\"偷用乙店月结单\"}"))
                .andReturn();
        assertThat(otherStatementApply.getResponse().getStatus()).isEqualTo(404);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_invoice WHERE merchant_id=" + MERCHANT_B))
                .isEqualTo(1L);
        covered.add("POST /merchant/settlement/invoice/apply");

        // M9-11 发票列表：A 列表只有自己的发票
        MvcResult invoiceList = mockMvc.perform(get("/merchant/settlement/invoice/list")
                        .param("pageSize", "50")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(invoiceList.getResponse().getStatus()).isEqualTo(200);
        List<Long> invoiceIds = ids(JSON.readTree(invoiceList.getResponse().getContentAsString())
                .get("data").get("list"), "id");
        assertThat(invoiceIds).contains(INVOICE_A).doesNotContain(INVOICE_B);
        covered.add("GET /merchant/settlement/invoice/list");

        // M9-12 发票详情：A 查 B 发票 404
        MvcResult otherInvoiceDetail = mockMvc.perform(get("/merchant/settlement/invoice/" + INVOICE_B)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(otherInvoiceDetail.getResponse().getStatus()).isEqualTo(404);
        covered.add("GET /merchant/settlement/invoice/{id}");

        // A/B 两个令牌都还活着（B 未被 A 的操作影响）
        MvcResult profileB = mockMvc.perform(get("/merchant/profile")
                        .header("Authorization", "Bearer " + tokenB))
                .andReturn();
        assertThat(profileB.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(profileB.getResponse().getContentAsString()).get("data").get("merchantId").asLong())
                .isEqualTo(MERCHANT_B);

        // 清单覆盖：35 条由本测试现场解析的清单逐条核对，少一条都失败
        Set<String> inventory = parseInventoryKeys();
        assertThat(inventory).as("清单 §2 商家面接口解析没吃进 35 条").hasSize(35);
        assertThat(covered).as("清单 §2 商家面接口必须逐条有跨商家/负向断言").containsExactlyInAnyOrderElementsOf(inventory);
    }

    // ---------------- 批量导出 / 搜索 / 异步任务边界 ----------------

    @Test
    @DisplayName("商家面无导出接口；搜索只回自己；商家令牌打平台搜索/管理口 403；异步 ES 刷新只针对当前商家商品")
    void exportSearchCrossRealmAndAsyncAreContained() throws Exception {
        String tokenA = login(USERNAME_A, PASSWORD_A);

        // 批量导出：商家面没有导出映射，未登记路径 404 且不返回任何商品数据
        MvcResult export = mockMvc.perform(get("/merchant/product/export")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(export.getResponse().getStatus()).isEqualTo(404);
        assertThat(export.getResponse().getContentAsString()).doesNotContain("IT-MT6-B-商品");

        // 搜索：关键字指向 B 的商品，商家 A 的搜索仍不返回 B
        MvcResult search = mockMvc.perform(get("/merchant/product/list")
                        .param("keyword", "IT-MT6-B-商品")
                        .param("pageSize", "50")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(search.getResponse().getStatus()).isEqualTo(200);
        assertThat(ids(JSON.readTree(search.getResponse().getContentAsString()).get("data").get("list"), "id"))
                .doesNotContain(PRODUCT_B);

        // 跨面：商家令牌打平台搜索/商家管理/审计口一律 403
        for (String platformPath : List.of("/product/list", "/admin/merchant/list", "/admin/merchant/audit")) {
            MvcResult hit = mockMvc.perform(get(platformPath)
                            .header("Authorization", "Bearer " + tokenA))
                    .andReturn();
            assertThat(hit.getResponse().getStatus()).as("商家令牌打 %s 必须 403", platformPath).isEqualTo(403);
            assertThat(hit.getResponse().getContentAsString()).contains("MERCHANT_REALM_FORBIDDEN");
        }

        // 异步任务：A 改自己的商品只触发 A 商品的 ES 刷新，B 商品不会被顺带刷新
        MvcResult update = mockMvc.perform(post("/merchant/product/update/" + PRODUCT_A)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"IT-MT6-A-异步\"}"))
                .andReturn();
        assertThat(update.getResponse().getStatus()).isEqualTo(200);
        verify(productIndexSyncService).refreshAfterCommit(PRODUCT_A);
        verify(productIndexSyncService, never()).refreshAfterCommit(PRODUCT_B);
    }

    // ---------------- 平台管理员全量可见 + 审计读口 ----------------

    @Test
    @DisplayName("平台管理员全量可见；商家写操作落审计（谁/哪个商家/动作/对象 id），平台可查、商家令牌 403")
    void platformAdminSeesAllAndAuditRecordsMerchantWrites() throws Exception {
        String tokenA = login(USERNAME_A, PASSWORD_A);
        String adminToken = StpUtil.createLoginSession(ADMIN_ID);

        // 商家 A 成功改自己商品 + 一次越权尝试（404）都应落审计
        MvcResult ownUpdate = mockMvc.perform(post("/merchant/product/update/" + PRODUCT_A)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"IT-MT6-A-审计\"}"))
                .andReturn();
        assertThat(ownUpdate.getResponse().getStatus()).isEqualTo(200);
        MvcResult forbiddenUpdate = mockMvc.perform(post("/merchant/product/update/" + PRODUCT_B)
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"HACKED\"}"))
                .andReturn();
        assertThat(forbiddenUpdate.getResponse().getStatus()).isEqualTo(404);

        // 平台管理员全量可见：商家列表与商品列表都能看到 A/B
        MvcResult merchantList = mockMvc.perform(get("/admin/merchant/list")
                        .param("keyword", "IT-MT6")
                        .param("pageSize", "50")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(merchantList.getResponse().getStatus()).isEqualTo(200);
        assertThat(merchantList.getResponse().getContentAsString()).contains("IT-MT6 甲店").contains("IT-MT6 乙店");
        MvcResult productList = mockMvc.perform(get("/product/list")
                        .param("keyword", "IT-MT6")
                        .param("pageSize", "100")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(productList.getResponse().getStatus()).isEqualTo(200);
        assertThat(ids(JSON.readTree(productList.getResponse().getContentAsString()).get("data").get("list"), "id"))
                .contains(PRODUCT_A, PRODUCT_B);

        // 平台读审计：谁（operatorUserId/operatorUsername）、哪个商家（merchantId）、什么动作、对象 id
        MvcResult audit = mockMvc.perform(get("/admin/merchant/audit")
                        .param("merchantId", String.valueOf(MERCHANT_A))
                        .param("pageSize", "50")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(audit.getResponse().getStatus()).isEqualTo(200);
        JsonNode auditBody = JSON.readTree(audit.getResponse().getContentAsString());
        assertThat(auditBody.get("code").asInt()).isEqualTo(200);
        JsonNode auditRows = auditBody.get("data").get("list");
        boolean foundSuccess = false;
        boolean foundForbiddenAttempt = false;
        for (JsonNode row : auditRows) {
            if (!"MerchantProductController#update".equals(row.get("action").asText())) {
                continue;
            }
            assertThat(row.get("merchantId").asLong()).isEqualTo(MERCHANT_A);
            assertThat(row.get("operatorUserId").asLong()).isEqualTo(USER_A);
            assertThat(row.get("operatorUsername").asText()).isEqualTo(USERNAME_A);
            String target = row.get("targetId").asText();
            if (target.contains("id=" + PRODUCT_A) && row.get("httpStatus").asInt() == 200) {
                foundSuccess = true;
            }
            if (target.contains("id=" + PRODUCT_B) && row.get("httpStatus").asInt() == 404) {
                foundForbiddenAttempt = true;
            }
        }
        assertThat(foundSuccess).as("A 成功改自己商品的审计行（动作/对象 id/结果 200）").isTrue();
        assertThat(foundForbiddenAttempt).as("A 越权改 B 商品的失败尝试也应留审计（404）").isTrue();

        // 直接查表：审计行真实落库，且按商家/动作过滤生效
        assertThat(scalarLong("SELECT COUNT(*) FROM ums_merchant_audit_log WHERE merchant_id=" + MERCHANT_A
                + " AND operator_username='" + USERNAME_A + "' AND action='MerchantProductController#update'"))
                .isGreaterThanOrEqualTo(1L);
        MvcResult filtered = mockMvc.perform(get("/admin/merchant/audit")
                        .param("merchantId", String.valueOf(MERCHANT_A))
                        .param("action", "MerchantProductController#update")
                        .param("pageSize", "50")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(filtered.getResponse().getStatus()).isEqualTo(200);
        for (JsonNode row : JSON.readTree(filtered.getResponse().getContentAsString()).get("data").get("list")) {
            assertThat(row.get("action").asText()).isEqualTo("MerchantProductController#update");
            assertThat(row.get("merchantId").asLong()).isEqualTo(MERCHANT_A);
        }
        // 商家 B 没写过任何操作，按 B 过滤应无审计行
        MvcResult auditB = mockMvc.perform(get("/admin/merchant/audit")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .param("pageSize", "50")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(auditB.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(auditB.getResponse().getContentAsString()).get("data").get("list")).isEmpty();

        // 平台读口本身要登录；商家令牌 403
        MvcResult anonymousAudit = mockMvc.perform(get("/admin/merchant/audit")).andReturn();
        assertThat(anonymousAudit.getResponse().getStatus()).isEqualTo(401);
        MvcResult merchantOnAudit = mockMvc.perform(get("/admin/merchant/audit")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(merchantOnAudit.getResponse().getStatus()).isEqualTo(403);
        assertThat(merchantOnAudit.getResponse().getContentAsString()).contains("MERCHANT_REALM_FORBIDDEN");
    }

    // ---------------- helpers ----------------

    private String login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/merchant/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andReturn();
        assertThat(result.getResponse().getStatus()).as("fixture login %s", username).isEqualTo(200);
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        assertThat(body.get("code").asInt()).isEqualTo(200);
        return body.get("data").get("token").asText();
    }

    private static List<Long> ids(JsonNode array, String field) {
        List<Long> out = new ArrayList<>();
        for (JsonNode row : array) {
            out.add(row.get(field).asLong());
        }
        return out;
    }

    private static Set<String> parseInventoryKeys() throws IOException {
        Path root = OpsApiProjectionGenerator.findRoot();
        Path file = root.resolve(INVENTORY_FILE);
        Set<String> keys = new LinkedHashSet<>();
        boolean inSection = false;
        Pattern inner = Pattern.compile("(GET|POST|PUT|DELETE|PATCH)\\s+(/[A-Za-z0-9_./{}-]+)");
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.startsWith("## 2.")) {
                inSection = true;
                continue;
            }
            if (inSection && line.startsWith("## 3.")) {
                break;
            }
            if (!inSection || !line.startsWith("|")) {
                continue;
            }
            String[] cells = line.split("\\|", -1);
            if (cells.length < 7 || !cells[1].trim().matches("M\\d+-\\d+")) {
                continue;
            }
            Matcher m = inner.matcher(cells[3]);
            while (m.find()) {
                keys.add(m.group(1) + " " + m.group(2));
            }
        }
        return keys;
    }

    private static byte[] probePng() {
        byte[] probe = new byte[64];
        int[] signature = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        for (int i = 0; i < signature.length; i++) {
            probe[i] = (byte) signature[i];
        }
        for (int i = signature.length; i < probe.length; i++) {
            probe[i] = (byte) (i * 7 + 1);
        }
        return probe;
    }

    private static long scalarLong(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String text(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }
}
