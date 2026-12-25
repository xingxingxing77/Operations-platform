package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.admin.merchant.settlement.service.LocalStubPayoutChannel;
import com.dev.mall.admin.merchant.settlement.dto.WithdrawalApplyParam;
import com.dev.mall.model.OmsMerchantWithdrawal;
import com.dev.mall.admin.merchant.settlement.service.MerchantWithdrawalService;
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

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * B-MT9-3 余额/流水/结算查询与提现全流程（M9-01~M9-07、P9-07~P9-14）。
 *
 * <p>夹具号段 995_43x/44x/9xx（与 B-MT9-1/2b 错开），@BeforeEach/@AfterEach 删净；
 * 打款桩通过 {@code mall.settlement.payout.channel=local} 装配，日志标「通道未验」。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token={{SECRET_mt93}}",
        "mall.settlement.sweep.enabled=false",
        "mall.settlement.payout.channel=local",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
class MerchantWithdrawalIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MERCHANT_A = 995_431L;
    private static final long MERCHANT_B = 995_432L;
    private static final long USER_A = 995_4311L;
    private static final long USER_B = 995_4321L;
    private static final String USERNAME_A = "it_mt93_a";
    private static final String USERNAME_B = "it_mt93_b";
    private static final String PASSWORD = "{{SECRET_afr4t3mq}}";
    private static final long ADMIN_ID = 998_999_311L;
    private static final String OPERATOR = "it-mt93-operator";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private MerchantWithdrawalService withdrawalService;
    @Autowired
    private LocalStubPayoutChannel localChannel;

    private String tokenA;
    private String tokenB;
    private String adminToken;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> "it-mt93-" + UUID.randomUUID());
    }

    @BeforeEach
    void setUp() throws Exception {
        clean();
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES "
                    + "(" + MERCHANT_A + ", 'IT-MT93-A', 'IT 提现甲店', 1, NOW(), NOW()),"
                    + "(" + MERCHANT_B + ", 'IT-MT93-B', 'IT 提现乙店', 1, NOW(), NOW())");
            s.execute("INSERT INTO ums_merchant_user (id, merchant_id, username, password, nick_name, role, status, create_time) VALUES "
                    + "(" + USER_A + ", " + MERCHANT_A + ", '" + USERNAME_A + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                    + "', 'A OWNER', 'OWNER', 1, NOW()),"
                    + "(" + USER_B + ", " + MERCHANT_B + ", '" + USERNAME_B + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                    + "', 'B OWNER', 'OWNER', 1, NOW())");
            s.execute("INSERT INTO oms_settlement_config (id, default_commission_rate, default_service_fee_rate, "
                    + "min_withdrawal_amount, configured, settle_cursor, reversal_cursor, create_time, update_time) VALUES "
                    + "(1, 0.0500, 0.0200, 1.00, 1, 0, 0, NOW(), NOW())");
            s.execute("INSERT INTO oms_merchant_balance (merchant_id, available_amount, frozen_amount, total_settled_amount, "
                    + "total_reversed_amount, total_withdrawn_amount, create_time, update_time) VALUES "
                    + "(" + MERCHANT_A + ", 100.00, 0.00, 100.00, 0.00, 0.00, NOW(), NOW()),"
                    + "(" + MERCHANT_B + ", 50.00, 0.00, 50.00, 0.00, 0.00, NOW(), NOW())");
            s.execute("INSERT INTO oms_merchant_balance_ledger (merchant_id, entry_type, biz_no, amount, frozen_change, "
                    + "available_after, frozen_after, gross_amount, commission_amount, service_fee_amount, create_time) VALUES "
                    + "(" + MERCHANT_A + ", 'SETTLE', 'SEED-MT93-A', 100.00, 0.00, 100.00, 0.00, 100.00, 5.00, 2.00, NOW()),"
                    + "(" + MERCHANT_B + ", 'SETTLE', 'SEED-MT93-B', 50.00, 0.00, 50.00, 0.00, 50.00, 2.50, 1.00, NOW())");
            s.execute("INSERT INTO oms_merchant_settlement (id, sub_order_id, parent_order_id, merchant_id, merchant_gross_amount, "
                    + "goods_base_amount, commission_rate, commission_amount, service_fee_rate, service_fee_amount, settled_amount, "
                    + "reversed_gross_amount, reversed_commission_amount, reversed_service_fee_amount, reversed_net_amount, status, "
                    + "settled_at, create_time, update_time) VALUES "
                    + "(995941, 995901, 995801, " + MERCHANT_A + ", 100.00, 100.00, 0.0500, 5.00, 0.0200, 2.00, 93.00, "
                    + "0, 0, 0, 0, 1, NOW(), NOW(), NOW()),"
                    + "(995942, 995902, 995802, " + MERCHANT_B + ", 50.00, 50.00, 0.0500, 2.50, 0.0200, 1.00, 46.50, "
                    + "0, 0, 0, 0, 1, NOW(), NOW(), NOW())");
        }
        tokenA = login(USERNAME_A, PASSWORD);
        tokenB = login(USERNAME_B, PASSWORD);
        adminToken = StpUtil.createLoginSession(ADMIN_ID);
        UserDto user = new UserDto();
        user.setId(ADMIN_ID);
        user.setUsername(OPERATOR);
        user.setPermissionList(List.of());
        StpUtil.getSessionByLoginId(ADMIN_ID).set(AuthConstant.STP_ADMIN_INFO, user);
    }

    @AfterEach
    void tearDown() throws Exception {
        clean();
        StpUtil.logout(ADMIN_ID);
    }

    private static void clean() throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("DELETE FROM ums_merchant_audit_log WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_balance_ledger WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_settlement_adjust WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_settlement WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_withdrawal WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_balance WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_rate_log WHERE merchant_id IN (0," + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_settlement_config WHERE id=1");
            s.execute("DELETE FROM ums_merchant_user WHERE id IN (" + USER_A + "," + USER_B + ")");
            s.execute("DELETE FROM ums_merchant WHERE id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
        }
    }

    private String login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/merchant/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}")).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return JSON.readTree(result.getResponse().getContentAsString()).path("data").path("token").asText();
    }

    private MvcResult call(MvcResultSupplier supplier) throws Exception {
        return supplier.get();
    }

    private interface MvcResultSupplier {
        MvcResult get() throws Exception;
    }

    private MvcResult merchantGet(String token, String path) throws Exception {
        return mockMvc.perform(get(path).header("Authorization", "Bearer " + token)).andReturn();
    }

    private MvcResult merchantPost(String token, String path, String body) throws Exception {
        return mockMvc.perform(post(path).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body == null ? "{}" : body)).andReturn();
    }

    private MvcResult platformGet(String path) throws Exception {
        return mockMvc.perform(get(path).header("Authorization", "Bearer " + adminToken)).andReturn();
    }

    private MvcResult platformPost(String path, String body) throws Exception {
        return mockMvc.perform(post(path).header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON).content(body == null ? "{}" : body)).andReturn();
    }

    private static JsonNode body(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static void exec(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long scalarLong(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String scalarString(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static BigDecimal balance(long merchantId) throws Exception {
        return new BigDecimal(scalarString("SELECT available_amount FROM oms_merchant_balance WHERE merchant_id=" + merchantId));
    }

    private static BigDecimal frozen(long merchantId) throws Exception {
        return new BigDecimal(scalarString("SELECT frozen_amount FROM oms_merchant_balance WHERE merchant_id=" + merchantId));
    }

    @Test
    @DisplayName("M9-01~M9-07 查询隔离：余额/流水/结算/提现各自只认上下文商家，参数自报 merchantId 无效")
    void queryEndpointsAreScopedToMerchantContext() throws Exception {
        // M9-01：A 余额 + 有效费率；query 带 merchantId=B 忽略
        MvcResult balA = mockMvc.perform(get("/merchant/settlement/balance")
                .param("merchantId", String.valueOf(MERCHANT_B))
                .header("Authorization", "Bearer " + tokenA)).andReturn();
        assertThat(balA.getResponse().getStatus()).isEqualTo(200);
        JsonNode dataA = body(balA).get("data");
        assertThat(dataA.get("merchantId").asLong()).isEqualTo(MERCHANT_A);
        assertThat(dataA.get("availableAmount").decimalValue()).isEqualByComparingTo("100.00");
        assertThat(dataA.get("effectiveCommissionRate").decimalValue()).isEqualByComparingTo("0.0500");
        assertThat(dataA.get("effectiveServiceFeeRate").decimalValue()).isEqualByComparingTo("0.0200");
        assertThat(dataA.get("minWithdrawalAmount").decimalValue()).isEqualByComparingTo("1.00");
        assertThat(body(merchantGet(tokenB, "/merchant/settlement/balance")).get("data").get("merchantId").asLong())
                .isEqualTo(MERCHANT_B);

        // M9-02：A 流水只含 A；query 传 entryType 过滤生效
        JsonNode ledgerA = body(merchantGet(tokenA, "/merchant/settlement/ledger?pageSize=50&merchantId=" + MERCHANT_B))
                .get("data").get("list");
        assertThat(ledgerA.size()).isEqualTo(1);
        assertThat(ledgerA.get(0).get("merchantId").asLong()).isEqualTo(MERCHANT_A);
        assertThat(ledgerA.get(0).get("bizNo").asText()).isEqualTo("SEED-MT93-A");
        assertThat(body(merchantGet(tokenA, "/merchant/settlement/ledger?entryType=WITHDRAW_APPLY")).get("data").get("total").asLong())
                .isZero();

        // M9-03：A 结算记录只含 A；查 B 的 subOrderId 查不到
        JsonNode settlementsA = body(merchantGet(tokenA, "/merchant/settlement/settlements?pageSize=50")).get("data").get("list");
        assertThat(settlementsA.size()).isEqualTo(1);
        assertThat(settlementsA.get(0).get("subOrderId").asLong()).isEqualTo(995901);
        assertThat(body(merchantGet(tokenA, "/merchant/settlement/settlements?subOrderId=995902")).get("data").get("total").asLong())
                .isZero();

        // B 申请提现，A 的 M9-05 列表不可见；M9-06 详情/M9-07 取消越权 404
        MvcResult applyB = merchantPost(tokenB, "/merchant/settlement/withdrawal/apply",
                "{\"amount\":12.00,\"requestNo\":\"B-REQ-1\",\"remark\":\"B 提现\"}");
        assertThat(applyB.getResponse().getStatus()).isEqualTo(200);
        long withdrawalB = body(applyB).get("data").get("id").asLong();
        assertThat(balance(MERCHANT_B)).isEqualByComparingTo("38.00");
        assertThat(frozen(MERCHANT_B)).isEqualByComparingTo("12.00");

        JsonNode withdrawalListA = body(merchantGet(tokenA, "/merchant/settlement/withdrawal/list?pageSize=50&merchantId=" + MERCHANT_B))
                .get("data").get("list");
        assertThat(withdrawalListA.size()).isZero();
        assertThat(merchantGet(tokenA, "/merchant/settlement/withdrawal/" + withdrawalB).getResponse().getStatus()).isEqualTo(404);
        assertThat(merchantPost(tokenA, "/merchant/settlement/withdrawal/" + withdrawalB + "/cancel", null).getResponse().getStatus())
                .isEqualTo(404);
        assertThat(scalarLong("SELECT status FROM oms_merchant_withdrawal WHERE id=" + withdrawalB)).isZero();
        assertThat(frozen(MERCHANT_B)).isEqualByComparingTo("12.00");

        // 平台查询：P9-07 余额 / P9-08 流水（merchantId 必填）/ P9-09 结算 / P9-10 列表 / P9-11 详情
        JsonNode platformBalanceB = body(platformGet("/admin/merchant/settlement/balance/" + MERCHANT_B)).get("data");
        assertThat(platformBalanceB.get("availableAmount").decimalValue()).isEqualByComparingTo("38.00");
        assertThat(platformBalanceB.get("frozenAmount").decimalValue()).isEqualByComparingTo("12.00");
        assertThat(platformGet("/admin/merchant/settlement/balance/999999").getResponse().getStatus()).isEqualTo(200);
        assertThat(body(platformGet("/admin/merchant/settlement/balance/999999")).get("code").asLong()).isEqualTo(404);
        assertThat(body(platformGet("/admin/merchant/settlement/ledger")).get("code").asLong()).isEqualTo(400);
        JsonNode platformLedgerB = body(platformGet("/admin/merchant/settlement/ledger?merchantId=" + MERCHANT_B))
                .get("data").get("list");
        boolean hasSeedB = false;
        for (JsonNode row : platformLedgerB) {
            assertThat(row.get("merchantId").asLong()).isEqualTo(MERCHANT_B);
            if ("SEED-MT93-B".equals(row.get("bizNo").asText())) {
                hasSeedB = true;
            }
        }
        assertThat(hasSeedB).isTrue();
        assertThat(body(platformGet("/admin/merchant/settlement/settlements?merchantId=" + MERCHANT_A)).get("data").get("total").asLong())
                .isEqualTo(1);
        assertThat(body(platformGet("/admin/merchant/settlement/withdrawal/list?merchantId=" + MERCHANT_B)).get("data").get("total").asLong())
                .isEqualTo(1);
        assertThat(body(platformGet("/admin/merchant/settlement/withdrawal/" + withdrawalB)).get("data").get("id").asLong())
                .isEqualTo(withdrawalB);
        // 商家令牌访问平台结算口 403（跨面）
        assertThat(merchantGet(tokenA, "/admin/merchant/settlement/balance/" + MERCHANT_B).getResponse().getStatus())
                .isGreaterThanOrEqualTo(401);
    }

    @Test
    @DisplayName("提现全流程：申请冻结/幂等/非法金额、取消/审核拒绝解冻、线下打款凭据、本地桩打款、平台状态机")
    void withdrawalLifecycleAndBalanceLedger() throws Exception {
        // 申请 30：冻结；同 requestNo 同额幂等；异额 409；非法金额 400
        MvcResult apply1 = merchantPost(tokenA, "/merchant/settlement/withdrawal/apply",
                "{\"amount\":30.00,\"requestNo\":\"A-REQ-1\",\"remark\":\"第一笔\"}");
        assertThat(apply1.getResponse().getStatus()).isEqualTo(200);
        JsonNode w1 = body(apply1).get("data");
        long id1 = w1.get("id").asLong();
        assertThat(w1.get("status").asInt()).isZero();
        assertThat(w1.get("withdrawalNo").asText()).startsWith("WD");
        assertThat(balance(MERCHANT_A)).isEqualByComparingTo("70.00");
        assertThat(frozen(MERCHANT_A)).isEqualByComparingTo("30.00");
        // 商家写操作审计
        assertThat(scalarLong("SELECT COUNT(*) FROM ums_merchant_audit_log WHERE merchant_id=" + MERCHANT_A
                + " AND action='MerchantSettlementController#withdrawalApply' AND http_status=200")).isGreaterThanOrEqualTo(1);

        MvcResult dup = merchantPost(tokenA, "/merchant/settlement/withdrawal/apply",
                "{\"amount\":30.00,\"requestNo\":\"A-REQ-1\"}");
        assertThat(body(dup).get("data").get("id").asLong()).isEqualTo(id1);
        assertThat(balance(MERCHANT_A)).isEqualByComparingTo("70.00");
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_withdrawal WHERE merchant_id=" + MERCHANT_A)).isEqualTo(1);
        MvcResult dupDiff = merchantPost(tokenA, "/merchant/settlement/withdrawal/apply",
                "{\"amount\":20.00,\"requestNo\":\"A-REQ-1\"}");
        assertThat(dupDiff.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(dupDiff).get("code").asLong()).isEqualTo(409);
        assertThat(body(dupDiff).get("message").asText()).startsWith("WITHDRAWAL_DUPLICATE_REQUEST");

        for (String bad : List.of("{\"amount\":1000.00}", "{\"amount\":0.50}", "{\"amount\":-1}", "{\"amount\":1.234}")) {
            MvcResult r = merchantPost(tokenA, "/merchant/settlement/withdrawal/apply", bad);
            assertThat(r.getResponse().getStatus()).as("body=%s", bad).isEqualTo(400);
            assertThat(body(r).get("message").asText()).startsWith("WITHDRAWAL_AMOUNT_INVALID");
        }

        // 取消：解冻；重复取消 409
        MvcResult cancel1 = merchantPost(tokenA, "/merchant/settlement/withdrawal/" + id1 + "/cancel", null);
        assertThat(cancel1.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(cancel1).get("data").get("status").asInt()).isEqualTo(4);
        assertThat(balance(MERCHANT_A)).isEqualByComparingTo("100.00");
        assertThat(frozen(MERCHANT_A)).isEqualByComparingTo("0.00");
        assertThat(scalarString("SELECT CONCAT(entry_type,'/',amount,'/',frozen_change) FROM oms_merchant_balance_ledger "
                + "WHERE biz_no='WITHDRAW_CANCEL:" + id1 + "'")).isEqualTo("WITHDRAW_CANCEL/30.00/-30.00");
        MvcResult cancelAgain = merchantPost(tokenA, "/merchant/settlement/withdrawal/" + id1 + "/cancel", null);
        assertThat(cancelAgain.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(cancelAgain).get("message").asText()).startsWith("WITHDRAWAL_STATUS_CONFLICT");

        // 审核通过 → 商家不可取消、重复审批/拒绝均 409；随后线下打款
        long id2 = body(merchantPost(tokenA, "/merchant/settlement/withdrawal/apply",
                "{\"amount\":20.00,\"requestNo\":\"A-REQ-2\"}")).get("data").get("id").asLong();
        assertThat(balance(MERCHANT_A)).isEqualByComparingTo("80.00");
        assertThat(frozen(MERCHANT_A)).isEqualByComparingTo("20.00");
        MvcResult approve2 = platformPost("/admin/merchant/settlement/withdrawal/" + id2 + "/approve", "{\"remark\":\"同意\"}");
        assertThat(approve2.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(approve2).get("data").get("status").asInt()).isEqualTo(1);
        assertThat(body(approve2).get("data").get("reviewBy").asText()).isEqualTo(OPERATOR);
        MvcResult approve2Again = platformPost("/admin/merchant/settlement/withdrawal/" + id2 + "/approve", null);
        assertThat(body(approve2Again).get("code").asLong()).isEqualTo(409);
        MvcResult merchantCancelApproved = merchantPost(tokenA, "/merchant/settlement/withdrawal/" + id2 + "/cancel", null);
        assertThat(merchantCancelApproved.getResponse().getStatus()).isEqualTo(409);
        MvcResult rejectApproved = platformPost("/admin/merchant/settlement/withdrawal/" + id2 + "/reject", null);
        assertThat(body(rejectApproved).get("code").asLong()).isEqualTo(409);

        // 线下打款：缺凭证 400 保持状态 1；带凭证成功；重复打款幂等不重复扣
        MvcResult noVoucher = platformPost("/admin/merchant/settlement/withdrawal/" + id2 + "/payout",
                "{\"channel\":\"offline\"}");
        assertThat(noVoucher.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(noVoucher).get("code").asLong()).isEqualTo(400);
        assertThat(body(noVoucher).get("message").asText()).startsWith("PAYOUT_VOUCHER_REQUIRED");
        assertThat(scalarLong("SELECT status FROM oms_merchant_withdrawal WHERE id=" + id2)).isEqualTo(1);
        MvcResult paid2 = platformPost("/admin/merchant/settlement/withdrawal/" + id2 + "/payout",
                "{\"channel\":\"offline\",\"voucher\":\"BANK-20261219-001\"}");
        assertThat(paid2.getResponse().getStatus()).isEqualTo(200);
        JsonNode paid2Data = body(paid2).get("data");
        assertThat(paid2Data.get("status").asInt()).isEqualTo(2);
        assertThat(paid2Data.get("payoutChannel").asText()).isEqualTo("offline");
        assertThat(paid2Data.get("payoutVoucher").asText()).isEqualTo("BANK-20261219-001");
        assertThat(paid2Data.get("payoutTradeNo").asText()).isEqualTo("PO" + paid2Data.get("withdrawalNo").asText() + "-1");
        assertThat(balance(MERCHANT_A)).isEqualByComparingTo("80.00");
        assertThat(frozen(MERCHANT_A)).isEqualByComparingTo("0.00");
        assertThat(scalarString("SELECT total_withdrawn_amount FROM oms_merchant_balance WHERE merchant_id=" + MERCHANT_A))
                .isEqualTo("20.00");
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_balance_ledger WHERE biz_no='WITHDRAW_PAYOUT:" + id2 + "'"))
                .isEqualTo(1);
        MvcResult paid2Again = platformPost("/admin/merchant/settlement/withdrawal/" + id2 + "/payout",
                "{\"channel\":\"offline\",\"voucher\":\"BANK-OTHER\"}");
        assertThat(body(paid2Again).get("data").get("payoutVoucher").asText()).isEqualTo("BANK-20261219-001");
        assertThat(frozen(MERCHANT_A)).isEqualByComparingTo("0.00");
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_balance_ledger WHERE biz_no='WITHDRAW_PAYOUT:" + id2 + "'"))
                .isEqualTo(1);

        // 待审核拒绝：解冻 + 账本
        long id2r = body(merchantPost(tokenA, "/merchant/settlement/withdrawal/apply",
                "{\"amount\":20.00,\"requestNo\":\"A-REQ-2R\"}")).get("data").get("id").asLong();
        assertThat(balance(MERCHANT_A)).isEqualByComparingTo("60.00");
        assertThat(frozen(MERCHANT_A)).isEqualByComparingTo("20.00");
        MvcResult reject2r = platformPost("/admin/merchant/settlement/withdrawal/" + id2r + "/reject", "{\"remark\":\"资料不全\"}");
        assertThat(reject2r.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(reject2r).get("data").get("status").asInt()).isEqualTo(3);
        assertThat(balance(MERCHANT_A)).isEqualByComparingTo("80.00");
        assertThat(frozen(MERCHANT_A)).isEqualByComparingTo("0.00");
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_balance_ledger WHERE biz_no='WITHDRAW_REJECT:" + id2r + "'"))
                .isEqualTo(1);

        // 本地模拟通道打款：调用桩一次，日志标「通道未验」
        long id3 = body(merchantPost(tokenA, "/merchant/settlement/withdrawal/apply",
                "{\"amount\":15.00,\"requestNo\":\"A-REQ-3\"}")).get("data").get("id").asLong();
        platformPost("/admin/merchant/settlement/withdrawal/" + id3 + "/approve", null);
        int callsBefore = localChannel.payoutCalls();
        MvcResult localPaid = platformPost("/admin/merchant/settlement/withdrawal/" + id3 + "/payout",
                "{\"channel\":\"local\"}");
        assertThat(localPaid.getResponse().getStatus()).isEqualTo(200);
        JsonNode localData = body(localPaid).get("data");
        assertThat(localData.get("status").asInt()).isEqualTo(2);
        assertThat(localData.get("payoutChannel").asText()).isEqualTo("local");
        assertThat(localChannel.payoutCalls()).isEqualTo(callsBefore + 1);
        assertThat(localChannel.hasPaid(localData.get("payoutTradeNo").asText())).isTrue();
        assertThat(balance(MERCHANT_A)).isEqualByComparingTo("65.00");
        assertThat(frozen(MERCHANT_A)).isEqualByComparingTo("0.00");
        assertThat(scalarString("SELECT total_withdrawn_amount FROM oms_merchant_balance WHERE merchant_id=" + MERCHANT_A))
                .isEqualTo("35.00");

        // 已打款单：再次拒绝 409；再打款幂等直接返回
        assertThat(body(platformPost("/admin/merchant/settlement/withdrawal/" + id3 + "/reject", null)).get("code").asLong())
                .isEqualTo(409);
        MvcResult paidAgain = platformPost("/admin/merchant/settlement/withdrawal/" + id3 + "/payout",
                "{\"channel\":\"alipay\"}");
        assertThat(body(paidAgain).get("data").get("status").asInt()).isEqualTo(2);

        // 未知通道：审核通过后 400，保持状态 1
        long id5 = body(merchantPost(tokenA, "/merchant/settlement/withdrawal/apply",
                "{\"amount\":5.00,\"requestNo\":\"A-REQ-5\"}")).get("data").get("id").asLong();
        platformPost("/admin/merchant/settlement/withdrawal/" + id5 + "/approve", null);
        MvcResult unknownChannel = platformPost("/admin/merchant/settlement/withdrawal/" + id5 + "/payout",
                "{\"channel\":\"alipay\"}");
        assertThat(unknownChannel.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(unknownChannel).get("code").asLong()).isEqualTo(400);
        assertThat(body(unknownChannel).get("message").asText()).startsWith("PAYOUT_CHANNEL_UNAVAILABLE");
        assertThat(scalarLong("SELECT status FROM oms_merchant_withdrawal WHERE id=" + id5)).isEqualTo(1);
        assertThat(frozen(MERCHANT_A)).isEqualByComparingTo("5.00");
        assertThat(body(merchantGet(tokenA, "/merchant/settlement/withdrawal/list?status=2&pageSize=50")).get("data").get("total").asLong())
                .isEqualTo(2);
    }

    @Test
    @DisplayName("负余额时已审核通过待打款仍照常打款（只校验冻结足够，不校验可用余额）")
    void approvedPayoutStillPaysWhenAvailableNegative() throws Exception {
        long id = body(merchantPost(tokenA, "/merchant/settlement/withdrawal/apply",
                "{\"amount\":20.00,\"requestNo\":\"A-NEG\"}")).get("data").get("id").asLong();
        platformPost("/admin/merchant/settlement/withdrawal/" + id + "/approve", null);
        // 模拟审核后退款冲减把可用余额打成负数
        exec("UPDATE oms_merchant_balance SET available_amount=-5.00 WHERE merchant_id=" + MERCHANT_A);
        MvcResult paid = platformPost("/admin/merchant/settlement/withdrawal/" + id + "/payout",
                "{\"channel\":\"offline\",\"voucher\":\"BANK-NEG-1\"}");
        assertThat(paid.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(paid).get("data").get("status").asInt()).isEqualTo(2);
        assertThat(balance(MERCHANT_A)).isEqualByComparingTo("-5.00");
        assertThat(frozen(MERCHANT_A)).isEqualByComparingTo("0.00");
        assertThat(scalarLong("SELECT total_withdrawn_amount FROM oms_merchant_balance WHERE merchant_id=" + MERCHANT_A))
                .isEqualTo(20L);
    }

    @Test
    @DisplayName("并发同 requestNo 申请：只生成一行、只冻结一次")
    void concurrentSameRequestNoApplyingOnlyFreezesOnce() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<OmsMerchantWithdrawal> f1;
        Future<OmsMerchantWithdrawal> f2;
        try {
            f1 = pool.submit(() -> {
                start.await();
                return withdrawalService.apply(MERCHANT_A, applyParam("30.00", "A-RACE"));
            });
            f2 = pool.submit(() -> {
                start.await();
                return withdrawalService.apply(MERCHANT_A, applyParam("30.00", "A-RACE"));
            });
            start.countDown();
            OmsMerchantWithdrawal r1 = f1.get(30, TimeUnit.SECONDS);
            OmsMerchantWithdrawal r2 = f2.get(30, TimeUnit.SECONDS);
            assertThat(r1.getId()).isEqualTo(r2.getId());
        } finally {
            pool.shutdownNow();
        }
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_withdrawal WHERE merchant_id=" + MERCHANT_A
                + " AND request_no='A-RACE'")).isEqualTo(1);
        assertThat(balance(MERCHANT_A)).isEqualByComparingTo("70.00");
        assertThat(frozen(MERCHANT_A)).isEqualByComparingTo("30.00");
    }

    private static WithdrawalApplyParam applyParam(String amount, String requestNo) {
        WithdrawalApplyParam param = new WithdrawalApplyParam();
        param.setAmount(new BigDecimal(amount));
        param.setRequestNo(requestNo);
        return param;
    }
}
