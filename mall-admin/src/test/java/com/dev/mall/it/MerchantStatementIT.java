package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.model.OmsMerchantStatement;
import com.dev.mall.admin.merchant.settlement.service.MerchantStatementService;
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
 * B-MT9-4 月结单生成与查询（M9-08~M9-09、P9-15~P9-17）。
 *
 * <p>夹具号段 995_44x/45x/9xx；月份取相对数据库当前月的已结束月份，避免跨月日期失效。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token={{SECRET_mt94}}",
        "mall.settlement.sweep.enabled=false",
        "mall.settlement.statement.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
class MerchantStatementIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MERCHANT_A = 995_441L;
    private static final long MERCHANT_B = 995_442L;
    private static final long MERCHANT_C = 995_443L;
    private static final long USER_A = 995_4411L;
    private static final long USER_B = 995_4421L;
    private static final String USERNAME_A = "it_mt94_a";
    private static final String USERNAME_B = "it_mt94_b";
    private static final String PASSWORD = "{{SECRET_mt94pass}}";
    private static final long ADMIN_ID = 998_999_312L;
    private static final String OPERATOR = "it-mt94-operator";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private MerchantStatementService statementService;

    private String tokenA;
    private String adminToken;
    private String currentMonth;
    private String closedMonth;
    private String openingMonth;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> "it-mt94-" + UUID.randomUUID());
    }

    @BeforeEach
    void setUp() throws Exception {
        clean();
        currentMonth = YearMonth.now().toString();
        closedMonth = YearMonth.now().minusMonths(1).toString();
        openingMonth = YearMonth.now().minusMonths(2).toString();
        String openingDay = openingMonth + "-05 10:00:00";
        String closedDay = closedMonth + "-15 10:00:00";
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES "
                    + "(" + MERCHANT_A + ", 'IT-MT94-A', 'IT 月结甲店', 1, NOW(), NOW()),"
                    + "(" + MERCHANT_B + ", 'IT-MT94-B', 'IT 月结乙店', 1, NOW(), NOW()),"
                    + "(" + MERCHANT_C + ", 'IT-MT94-C', 'IT 月结丙店', 1, NOW(), NOW())");
            s.execute("INSERT INTO ums_merchant_user (id, merchant_id, username, password, nick_name, role, status, create_time) VALUES "
                    + "(" + USER_A + ", " + MERCHANT_A + ", '" + USERNAME_A + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                    + "', 'A OWNER', 'OWNER', 1, NOW()),"
                    + "(" + USER_B + ", " + MERCHANT_B + ", '" + USERNAME_B + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                    + "', 'B OWNER', 'OWNER', 1, NOW())");
            // A：期初 100；当月 SETTLE 200(毛利220/佣12/费8)、REFUND_REVERSAL -50(毛60/佣6/费4)、
            //    WITHDRAW_APPLY -40 冻结+40、WITHDRAW_PAYOUT 冻结-30；期末可提 210、冻结 10、净服务费 10。
            s.execute("INSERT INTO oms_merchant_balance_ledger (merchant_id, entry_type, biz_no, withdrawal_id, amount, "
                    + "frozen_change, available_after, frozen_after, gross_amount, commission_amount, service_fee_amount, create_time) VALUES "
                    + "(" + MERCHANT_A + ", 'SETTLE', 'SEED-MT94-A-OPEN', NULL, 100.00, 0.00, 100.00, 0.00, 110.00, 6.00, 4.00, '" + openingDay + "'),"
                    + "(" + MERCHANT_A + ", 'SETTLE', 'SEED-MT94-A-SETTLE', NULL, 200.00, 0.00, 300.00, 0.00, 220.00, 12.00, 8.00, '" + closedDay + "'),"
                    + "(" + MERCHANT_A + ", 'REFUND_REVERSAL', 'SEED-MT94-A-REFUND', NULL, -50.00, 0.00, 250.00, 0.00, 60.00, 6.00, 4.00, '" + closedDay + "'),"
                    + "(" + MERCHANT_A + ", 'WITHDRAW_APPLY', 'SEED-MT94-A-WA', 994401, -40.00, 40.00, 210.00, 40.00, NULL, NULL, NULL, '" + closedDay + "'),"
                    + "(" + MERCHANT_A + ", 'WITHDRAW_PAYOUT', 'SEED-MT94-A-WP', 994401, 0.00, -30.00, 210.00, 10.00, NULL, NULL, NULL, '" + closedDay + "'),"
                    + "(" + MERCHANT_B + ", 'SETTLE', 'SEED-MT94-B-OPEN', NULL, 50.00, 0.00, 50.00, 0.00, 55.00, 3.00, 2.00, '" + openingDay + "')");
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
            s.execute("DELETE FROM oms_merchant_invoice WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + ")");
            s.execute("DELETE FROM oms_merchant_statement WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + ")");
            s.execute("DELETE FROM oms_merchant_balance_ledger WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + ")");
            s.execute("DELETE FROM oms_merchant_balance WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + ")");
            s.execute("DELETE FROM ums_merchant_user WHERE id IN (" + USER_A + "," + USER_B + ")");
            s.execute("DELETE FROM ums_merchant WHERE id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + ")");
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

    @Test
    @DisplayName("P9-15 生成口径：期初/结算/冲减/提现/净服务费/期末与流水一致，重复生成幂等")
    void generateStatementMatchesLedgerAndIsIdempotent() throws Exception {
        MvcResult generate = mockMvc.perform(post("/admin/merchant/settlement/statement/generate")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"month\":\"" + closedMonth + "\",\"merchantId\":" + MERCHANT_A + "}"))
                .andReturn();
        assertThat(generate.getResponse().getStatus()).isEqualTo(200);
        JsonNode rows = body(generate).get("data");
        assertThat(rows.size()).isEqualTo(1);
        JsonNode a = rows.get(0);
        assertThat(a.get("merchantId").asLong()).isEqualTo(MERCHANT_A);
        assertThat(a.get("statementMonth").asText()).isEqualTo(closedMonth);
        assertThat(a.get("openingAvailable").decimalValue()).isEqualByComparingTo("100.00");
        assertThat(a.get("openingFrozen").decimalValue()).isEqualByComparingTo("0.00");
        assertThat(a.get("settledGross").decimalValue()).isEqualByComparingTo("220.00");
        assertThat(a.get("settledCommission").decimalValue()).isEqualByComparingTo("12.00");
        assertThat(a.get("settledServiceFee").decimalValue()).isEqualByComparingTo("8.00");
        assertThat(a.get("settledNet").decimalValue()).isEqualByComparingTo("200.00");
        assertThat(a.get("refundReversalGross").decimalValue()).isEqualByComparingTo("60.00");
        assertThat(a.get("refundReversalCommission").decimalValue()).isEqualByComparingTo("6.00");
        assertThat(a.get("refundReversalServiceFee").decimalValue()).isEqualByComparingTo("4.00");
        assertThat(a.get("refundReversalNet").decimalValue()).isEqualByComparingTo("50.00");
        assertThat(a.get("withdrawalAmount").decimalValue()).isEqualByComparingTo("30.00");
        assertThat(a.get("withdrawalCount").asInt()).isEqualTo(1);
        assertThat(a.get("netServiceCharge").decimalValue()).isEqualByComparingTo("10.00");
        assertThat(a.get("closingAvailable").decimalValue()).isEqualByComparingTo("210.00");
        assertThat(a.get("closingFrozen").decimalValue()).isEqualByComparingTo("10.00");
        long statementId = a.get("id").asLong();

        MvcResult regenerate = mockMvc.perform(post("/admin/merchant/settlement/statement/generate")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"month\":\"" + closedMonth + "\",\"merchantId\":" + MERCHANT_A + "}"))
                .andReturn();
        JsonNode again = body(regenerate).get("data").get(0);
        assertThat(again.get("id").asLong()).isEqualTo(statementId);
        assertThat(again.get("netServiceCharge").decimalValue()).isEqualByComparingTo("10.00");
        assertThat(again.get("closingAvailable").decimalValue()).isEqualByComparingTo("210.00");
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_statement WHERE merchant_id=" + MERCHANT_A
                + " AND statement_month='" + closedMonth + "'")).isEqualTo(1L);
    }

    @Test
    @DisplayName("P9-15 批量生成只覆盖当月有流水或有期初余额的商家；未结束月份 409、格式非法 400、缺商家 404")
    void batchGenerationAndMonthGuards() throws Exception {
        MvcResult batch = mockMvc.perform(post("/admin/merchant/settlement/statement/generate")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"month\":\"" + closedMonth + "\"}"))
                .andReturn();
        assertThat(batch.getResponse().getStatus()).isEqualTo(200);
        List<Long> ids = ids(body(batch).get("data"), "merchantId");
        assertThat(ids).contains(MERCHANT_A, MERCHANT_B).doesNotContain(MERCHANT_C);
        JsonNode b = find(body(batch).get("data"), MERCHANT_B);
        assertThat(b.get("openingAvailable").decimalValue()).isEqualByComparingTo("50.00");
        assertThat(b.get("closingAvailable").decimalValue()).isEqualByComparingTo("50.00");
        assertThat(b.get("settledNet").decimalValue()).isEqualByComparingTo("0.00");
        assertThat(b.get("withdrawalCount").asInt()).isZero();

        MvcResult current = mockMvc.perform(post("/admin/merchant/settlement/statement/generate")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"month\":\"" + currentMonth + "\"}"))
                .andReturn();
        assertThat(current.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(current).get("code").asLong()).isEqualTo(409);
        assertThat(body(current).get("message").asText()).contains("STATEMENT_MONTH_NOT_CLOSED");

        MvcResult badMonth = mockMvc.perform(post("/admin/merchant/settlement/statement/generate")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"month\":\"2026-13\"}"))
                .andReturn();
        assertThat(body(badMonth).get("code").asLong()).isEqualTo(400);
        assertThat(body(badMonth).get("message").asText()).contains("STATEMENT_MONTH_INVALID");

        MvcResult noMerchant = mockMvc.perform(post("/admin/merchant/settlement/statement/generate")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"month\":\"" + closedMonth + "\",\"merchantId\":99999999}"))
                .andReturn();
        assertThat(body(noMerchant).get("code").asLong()).isEqualTo(404);
    }

    @Test
    @DisplayName("定时生成上月月结单：generatePreviousMonth 生成已结束月份并幂等")
    void generatePreviousMonthRunsForClosedMonth() {
        List<OmsMerchantStatement> generated = statementService.generatePreviousMonth();
        assertThat(generated).extracting(OmsMerchantStatement::getMerchantId)
                .contains(MERCHANT_A, MERCHANT_B).doesNotContain(MERCHANT_C);
        OmsMerchantStatement a = generated.stream().filter(s -> s.getMerchantId() == MERCHANT_A).findFirst().orElseThrow();
        assertThat(a.getStatementMonth()).isEqualTo(closedMonth);
        assertThat(a.getNetServiceCharge()).isEqualByComparingTo("10.00");
        List<OmsMerchantStatement> again = statementService.generatePreviousMonth();
        assertThat(again).hasSameSizeAs(generated);
    }

    @Test
    @DisplayName("M9-08~M9-09 查询隔离：商家只看到自己的月结单，查 B 的 404；平台可按商家/月份查")
    void statementQueriesAreScoped() throws Exception {
        mockMvc.perform(post("/admin/merchant/settlement/statement/generate")
                .header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"month\":\"" + closedMonth + "\"}")).andReturn();
        long statementA = scalarLong("SELECT id FROM oms_merchant_statement WHERE merchant_id=" + MERCHANT_A
                + " AND statement_month='" + closedMonth + "'");
        long statementB = scalarLong("SELECT id FROM oms_merchant_statement WHERE merchant_id=" + MERCHANT_B
                + " AND statement_month='" + closedMonth + "'");

        MvcResult listA = mockMvc.perform(get("/merchant/settlement/statement/list")
                        .param("pageSize", "50")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(listA.getResponse().getStatus()).isEqualTo(200);
        JsonNode rows = body(listA).get("data").get("list");
        assertThat(rows.size()).isEqualTo(1);
        assertThat(rows.get(0).get("merchantId").asLong()).isEqualTo(MERCHANT_A);

        MvcResult detailA = mockMvc.perform(get("/merchant/settlement/statement/" + statementA)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(detailA.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(detailA).get("data").get("id").asLong()).isEqualTo(statementA);

        MvcResult detailB = mockMvc.perform(get("/merchant/settlement/statement/" + statementB)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(detailB.getResponse().getStatus()).isEqualTo(404);
        assertThat(body(detailB).get("message").asText()).contains("MERCHANT_RESOURCE_NOT_FOUND");

        MvcResult platformList = mockMvc.perform(get("/admin/merchant/settlement/statement/list")
                        .param("month", closedMonth)
                        .param("pageSize", "50")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(platformList.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(platformList).get("data").get("total").asLong()).isGreaterThanOrEqualTo(2);
        MvcResult platformDetail = mockMvc.perform(get("/admin/merchant/settlement/statement/" + statementB)
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(body(platformDetail).get("data").get("merchantId").asLong()).isEqualTo(MERCHANT_B);
        MvcResult platformMissing = mockMvc.perform(get("/admin/merchant/settlement/statement/99999999")
                        .header("Authorization", "Bearer " + adminToken))
                .andReturn();
        assertThat(body(platformMissing).get("code").asLong()).isEqualTo(404);

        MvcResult badFilter = mockMvc.perform(get("/merchant/settlement/statement/list")
                        .param("month", "2026/11")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertThat(badFilter.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(badFilter).get("message").asText()).contains("STATEMENT_MONTH_INVALID");
    }

    private static List<Long> ids(JsonNode rows, String field) {
        List<Long> out = new java.util.ArrayList<>();
        for (JsonNode row : rows) {
            out.add(row.get(field).asLong());
        }
        return out;
    }

    private static JsonNode find(JsonNode rows, long merchantId) {
        for (JsonNode row : rows) {
            if (row.get("merchantId").asLong() == merchantId) {
                return row;
            }
        }
        throw new AssertionError("未找到 merchantId=" + merchantId);
    }

    private static long scalarLong(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
