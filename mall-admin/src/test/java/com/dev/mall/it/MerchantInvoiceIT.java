package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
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

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B-MT9-4 佣金/服务费发票申请与平台处理（M9-10~M9-12、P9-18~P9-21）。
 *
 * <p>夹具号段 995_45x/46x/9xx；月结单直接种表（金额与口径由 MerchantStatementIT 覆盖）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token={{SECRET_mt94i}}",
        "mall.settlement.sweep.enabled=false",
        "mall.settlement.statement.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
class MerchantInvoiceIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MERCHANT_A = 995_451L;
    private static final long MERCHANT_B = 995_452L;
    private static final long USER_A = 995_4511L;
    private static final long USER_B = 995_4521L;
    private static final String USERNAME_A = "it_mt94i_a";
    private static final String USERNAME_B = "it_mt94i_b";
    private static final String PASSWORD = "{{SECRET_mt94ipass}}";
    private static final long ADMIN_ID = 998_999_313L;
    private static final String OPERATOR = "it-mt94i-operator";
    private static final long STATEMENT_A_OK = 995_461L;
    private static final long STATEMENT_A_ZERO = 995_462L;
    private static final long STATEMENT_B_OK = 995_463L;

    @Autowired
    private MockMvc mockMvc;

    private String tokenA;
    private String adminToken;
    private String monthOk;
    private String monthZero;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> "it-mt94i-" + UUID.randomUUID());
    }

    @BeforeEach
    void setUp() throws Exception {
        clean();
        monthOk = YearMonth.now().minusMonths(1).toString();
        monthZero = YearMonth.now().minusMonths(2).toString();
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES "
                    + "(" + MERCHANT_A + ", 'IT-MT94I-A', 'IT 发票甲店', 1, NOW(), NOW()),"
                    + "(" + MERCHANT_B + ", 'IT-MT94I-B', 'IT 发票乙店', 1, NOW(), NOW())");
            s.execute("INSERT INTO ums_merchant_user (id, merchant_id, username, password, nick_name, role, status, create_time) VALUES "
                    + "(" + USER_A + ", " + MERCHANT_A + ", '" + USERNAME_A + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                    + "', 'A OWNER', 'OWNER', 1, NOW()),"
                    + "(" + USER_B + ", " + MERCHANT_B + ", '" + USERNAME_B + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                    + "', 'B OWNER', 'OWNER', 1, NOW())");
            s.execute("INSERT INTO oms_merchant_statement (id, merchant_id, statement_month, opening_available, opening_frozen, "
                    + "settled_gross, settled_commission, settled_service_fee, settled_net, refund_reversal_gross, "
                    + "refund_reversal_commission, refund_reversal_service_fee, refund_reversal_net, withdrawal_amount, "
                    + "withdrawal_count, net_service_charge, closing_available, closing_frozen, generated_at, create_time, update_time) VALUES "
                    + "(" + STATEMENT_A_OK + ", " + MERCHANT_A + ", '" + monthOk + "', 0, 0, 220.00, 12.00, 8.00, 200.00, "
                    + "60.00, 6.00, 4.00, 50.00, 0.00, 0, 10.00, 200.00, 0, NOW(), NOW(), NOW()),"
                    + "(" + STATEMENT_A_ZERO + ", " + MERCHANT_A + ", '" + monthZero + "', 0, 0, 100.00, 5.00, 2.00, 93.00, "
                    + "50.00, 5.00, 2.00, 43.00, 0.00, 0, 0.00, 93.00, 0, NOW(), NOW(), NOW()),"
                    + "(" + STATEMENT_B_OK + ", " + MERCHANT_B + ", '" + monthOk + "', 0, 0, 220.00, 12.00, 8.00, 200.00, "
                    + "60.00, 6.00, 4.00, 50.00, 0.00, 0, 10.00, 200.00, 0, NOW(), NOW(), NOW())");
        }
        tokenA = login(USERNAME_A, PASSWORD);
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
            s.execute("DELETE FROM oms_merchant_invoice WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_statement WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_merchant_balance_ledger WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + ")");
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

    private static JsonNode body(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private MvcResult merchantPost(String path, String body) throws Exception {
        return mockMvc.perform(post(path).header("Authorization", "Bearer " + tokenA)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }

    private MvcResult platformPost(String path, String body) throws Exception {
        return mockMvc.perform(post(path).header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON).content(body == null ? "{}" : body)).andReturn();
    }

    @Test
    @DisplayName("M9-10 申请：金额取月结单净服务费、零额 400、重复 409、跨商家/不存在 404、被拒后可重申")
    void applyRulesAndReapplyAfterReject() throws Exception {
        MvcResult apply = merchantPost("/merchant/settlement/invoice/apply",
                "{\"statementId\":" + STATEMENT_A_OK + ",\"title\":\"IT 发票甲店\",\"taxNo\":\"91330000TEST\"}");
        assertThat(apply.getResponse().getStatus()).isEqualTo(200);
        JsonNode invoice = body(apply).get("data");
        assertThat(invoice.get("merchantId").asLong()).isEqualTo(MERCHANT_A);
        assertThat(invoice.get("statementId").asLong()).isEqualTo(STATEMENT_A_OK);
        assertThat(invoice.get("statementMonth").asText()).isEqualTo(monthOk);
        assertThat(invoice.get("amount").decimalValue()).isEqualByComparingTo("10.00");
        assertThat(invoice.get("status").asInt()).isZero();
        assertThat(invoice.get("invoiceNo").asText()).isNotBlank();
        long invoiceId = invoice.get("id").asLong();

        MvcResult duplicate = merchantPost("/merchant/settlement/invoice/apply",
                "{\"statementId\":" + STATEMENT_A_OK + ",\"title\":\"IT 发票甲店\"}");
        assertThat(duplicate.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(duplicate).get("message").asText()).contains("INVOICE_ALREADY_EXISTS");

        MvcResult zero = merchantPost("/merchant/settlement/invoice/apply",
                "{\"statementId\":" + STATEMENT_A_ZERO + ",\"title\":\"IT 发票甲店\"}");
        assertThat(zero.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(zero).get("message").asText()).contains("INVOICE_AMOUNT_ZERO");

        MvcResult other = merchantPost("/merchant/settlement/invoice/apply",
                "{\"statementId\":" + STATEMENT_B_OK + ",\"title\":\"偷用乙店月结单\"}");
        assertThat(other.getResponse().getStatus()).isEqualTo(404);
        assertThat(body(other).get("message").asText()).contains("MERCHANT_RESOURCE_NOT_FOUND");

        MvcResult missing = merchantPost("/merchant/settlement/invoice/apply",
                "{\"statementId\":99999999,\"title\":\"不存在\"}");
        assertThat(missing.getResponse().getStatus()).isEqualTo(404);

        MvcResult noTitle = merchantPost("/merchant/settlement/invoice/apply",
                "{\"statementId\":" + STATEMENT_A_OK + "}");
        assertThat(noTitle.getResponse().getStatus()).isEqualTo(400);

        MvcResult reject = platformPost("/admin/merchant/settlement/invoice/" + invoiceId + "/reject",
                "{\"remark\":\"抬头有误\"}");
        assertThat(reject.getResponse().getStatus()).isEqualTo(200);
        JsonNode rejected = body(reject).get("data");
        assertThat(rejected.get("status").asInt()).isEqualTo(2);
        assertThat(rejected.get("handleRemark").asText()).isEqualTo("抬头有误");
        assertThat(rejected.get("handleBy").asText()).isEqualTo(OPERATOR);

        MvcResult reapply = merchantPost("/merchant/settlement/invoice/apply",
                "{\"statementId\":" + STATEMENT_A_OK + ",\"title\":\"IT 发票甲店（更正）\"}");
        assertThat(reapply.getResponse().getStatus()).isEqualTo(200);
        JsonNode second = body(reapply).get("data");
        assertThat(second.get("id").asLong()).isNotEqualTo(invoiceId);
        assertThat(second.get("status").asInt()).isZero();
        assertThat(second.get("amount").decimalValue()).isEqualByComparingTo("10.00");
    }

    @Test
    @DisplayName("P9-20/P9-21 开票与拒绝：仅待开票可处理，非 0 状态 409，缺票号/票码 400")
    void issueAndRejectStateMachine() throws Exception {
        // 先造一条待开票申请（直接走接口）
        MvcResult apply = merchantPost("/merchant/settlement/invoice/apply",
                "{\"statementId\":" + STATEMENT_A_OK + ",\"title\":\"IT 发票甲店\"}");
        long invoiceA = body(apply).get("data").get("id").asLong();

        MvcResult missingNumber = platformPost("/admin/merchant/settlement/invoice/" + invoiceA + "/issue",
                "{\"invoiceCode\":\"3300\"}");
        assertThat(missingNumber.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(missingNumber).get("code").asLong()).isEqualTo(400);

        MvcResult issue = platformPost("/admin/merchant/settlement/invoice/" + invoiceA + "/issue",
                "{\"invoiceCode\":\"3300\",\"invoiceNumber\":\"00012345\","
                        + "\"invoiceFileUrl\":\"https://example.invalid/inv.pdf\",\"remark\":\"已开\"}");
        assertThat(issue.getResponse().getStatus()).isEqualTo(200);
        JsonNode issued = body(issue).get("data");
        assertThat(issued.get("status").asInt()).isEqualTo(1);
        assertThat(issued.get("invoiceCode").asText()).isEqualTo("3300");
        assertThat(issued.get("invoiceNumber").asText()).isEqualTo("00012345");
        assertThat(issued.get("invoiceFileUrl").asText()).isEqualTo("https://example.invalid/inv.pdf");
        assertThat(issued.get("handleBy").asText()).isEqualTo(OPERATOR);
        assertThat(issued.get("handleRemark").asText()).isEqualTo("已开");

        MvcResult issueAgain = platformPost("/admin/merchant/settlement/invoice/" + invoiceA + "/issue",
                "{\"invoiceCode\":\"3300\",\"invoiceNumber\":\"99999999\"}");
        assertThat(issueAgain.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(issueAgain).get("code").asLong()).isEqualTo(409);
        assertThat(body(issueAgain).get("message").asText()).contains("INVOICE_STATUS_CONFLICT");

        MvcResult rejectIssued = platformPost("/admin/merchant/settlement/invoice/" + invoiceA + "/reject",
                "{\"remark\":\"迟到的拒绝\"}");
        assertThat(rejectIssued.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(rejectIssued).get("code").asLong()).isEqualTo(409);

        MvcResult missing = platformPost("/admin/merchant/settlement/invoice/99999999/issue",
                "{\"invoiceCode\":\"1\",\"invoiceNumber\":\"2\"}");
        assertThat(body(missing).get("code").asLong()).isEqualTo(404);
    }

    @Test
    @DisplayName("M9-11~M9-12 查询隔离与 P9-18/P9-19：商家只看自己的发票，查 B 的 404；平台可按商家/月份/状态筛选")
    void invoiceQueriesAreScoped() throws Exception {
        MvcResult applyA = merchantPost("/merchant/settlement/invoice/apply",
                "{\"statementId\":" + STATEMENT_A_OK + ",\"title\":\"IT 发票甲店\"}");
        long invoiceA = body(applyA).get("data").get("id").asLong();
        String tokenB = login(USERNAME_B, PASSWORD);
        MvcResult applyB = mockMvc.perform(post("/merchant/settlement/invoice/apply")
                        .header("Authorization", "Bearer " + tokenB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"statementId\":" + STATEMENT_B_OK + ",\"title\":\"IT 发票乙店\"}"))
                .andReturn();
        assertThat(applyB.getResponse().getStatus()).isEqualTo(200);
        long invoiceB = body(applyB).get("data").get("id").asLong();

        MvcResult listA = mockMvc.perform(get("/merchant/settlement/invoice/list")
                        .param("pageSize", "50")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(listA.getResponse().getStatus()).isEqualTo(200);
        JsonNode rows = body(listA).get("data").get("list");
        assertThat(rows.size()).isEqualTo(1);
        assertThat(rows.get(0).get("merchantId").asLong()).isEqualTo(MERCHANT_A);

        MvcResult detailA = mockMvc.perform(get("/merchant/settlement/invoice/" + invoiceA)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(detailA.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(detailA).get("data").get("id").asLong()).isEqualTo(invoiceA);

        MvcResult detailB = mockMvc.perform(get("/merchant/settlement/invoice/" + invoiceB)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(detailB.getResponse().getStatus()).isEqualTo(404);
        assertThat(body(detailB).get("message").asText()).contains("MERCHANT_RESOURCE_NOT_FOUND");

        MvcResult platformList = mockMvc.perform(get("/admin/merchant/settlement/invoice/list")
                        .param("month", monthOk)
                        .param("status", "0")
                        .param("pageSize", "50")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(platformList.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(platformList).get("data").get("total").asLong()).isEqualTo(2);
        MvcResult platformByMerchant = mockMvc.perform(get("/admin/merchant/settlement/invoice/list")
                        .param("merchantId", String.valueOf(MERCHANT_B))
                        .param("pageSize", "50")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(body(platformByMerchant).get("data").get("total").asLong()).isEqualTo(1);
        MvcResult platformDetail = mockMvc.perform(get("/admin/merchant/settlement/invoice/" + invoiceB)
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(body(platformDetail).get("data").get("merchantId").asLong()).isEqualTo(MERCHANT_B);
        MvcResult platformMissing = mockMvc.perform(get("/admin/merchant/settlement/invoice/99999999")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(body(platformMissing).get("code").asLong()).isEqualTo(404);

        MvcResult badStatus = mockMvc.perform(get("/merchant/settlement/invoice/list")
                        .param("status", "9")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(badStatus.getResponse().getStatus()).isEqualTo(400);
    }

    private static long scalarLong(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
