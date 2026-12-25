package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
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

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * B-MT9-1 结算配置与费率覆盖（P9-01~P9-05）：
 * 默认行自动创建（configured=0）、首次保存置 1 并记录费率变更、非法值固定错码、改全局默认时复核覆盖商家、
 * 单商家覆盖语义（缺省不改 / clear 布尔清覆盖）、费率历史分页，以及平台面登录态与跨面 403。
 *
 * <p>夹具号段 995_1xx（避开其他 IT 的 99x 号段），@BeforeEach/@AfterEach 删净配置行、费率记录与商家；
 * {@code oms_settlement_config} 是单行配置（id=1），每例从空表开始验证默认行自动创建。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token={{SECRET_mt9it}}",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
class MerchantSettlementConfigIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-mt9-" + UUID.randomUUID();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MERCHANT_A = 995_101L;
    private static final long MERCHANT_B = 995_102L;
    private static final long ADMIN_ID = 998_999_201L;
    private static final String OPERATOR = "it-mt9-operator";

    @Autowired
    private MockMvc mockMvc;

    private String adminToken;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void setUp() throws Exception {
        cleanFixtures();
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO ums_merchant (id, merchant_no, name, status, commission_rate, service_fee_rate, create_time, update_time) VALUES "
                    + "(" + MERCHANT_A + ", 'IT-MT9-A', 'IT 结算甲店', 1, NULL, NULL, NOW(), NOW()),"
                    + "(" + MERCHANT_B + ", 'IT-MT9-B', 'IT 结算乙店', 1, NULL, 0.6000, NOW(), NOW())");
        }
        adminToken = StpUtil.createLoginSession(ADMIN_ID);
        UserDto user = new UserDto();
        user.setId(ADMIN_ID);
        user.setUsername(OPERATOR);
        user.setPermissionList(List.of());
        StpUtil.getSessionByLoginId(ADMIN_ID).set(AuthConstant.STP_ADMIN_INFO, user);
    }

    @AfterEach
    void tearDown() throws Exception {
        cleanFixtures();
        StpUtil.logout(ADMIN_ID);
    }

    private static void cleanFixtures() throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("DELETE FROM oms_merchant_rate_log WHERE merchant_id IN (0, " + MERCHANT_A + ", " + MERCHANT_B + ")");
            s.execute("DELETE FROM oms_settlement_config WHERE id = 1");
            s.execute("DELETE FROM ums_merchant WHERE id IN (" + MERCHANT_A + ", " + MERCHANT_B + ")");
        }
    }

    private MvcResult getJson(String path) throws Exception {
        return mockMvc.perform(get(path).header("Authorization", "Bearer " + adminToken)).andReturn();
    }

    private MvcResult putJson(String path, String body) throws Exception {
        return mockMvc.perform(put(path).header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }

    private static JsonNode body(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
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

    @Test
    @DisplayName("P9-01/P9-02：首次读取自动建默认行 configured=0；首次保存置 1 并写费率记录")
    void configDefaultsAndFirstSave() throws Exception {
        MvcResult first = getJson("/admin/merchant/settlement/config");
        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = body(first).get("data");
        assertThat(data.get("configured").asInt()).isEqualTo(0);
        assertThat(data.get("defaultCommissionRate").decimalValue()).isEqualByComparingTo("0.0000");
        assertThat(data.get("defaultServiceFeeRate").decimalValue()).isEqualByComparingTo("0.0000");
        assertThat(data.get("minWithdrawalAmount").decimalValue()).isEqualByComparingTo("1.00");
        assertThat(scalarLong("SELECT configured FROM oms_settlement_config WHERE id=1")).isEqualTo(0);

        MvcResult saved = putJson("/admin/merchant/settlement/config",
                "{\"defaultCommissionRate\":0.05,\"defaultServiceFeeRate\":0.02,\"minWithdrawalAmount\":10.00,\"remark\":\"初始配置\"}");
        assertThat(saved.getResponse().getStatus()).isEqualTo(200);
        JsonNode savedData = body(saved).get("data");
        assertThat(savedData.get("configured").asInt()).isEqualTo(1);
        assertThat(savedData.get("defaultCommissionRate").decimalValue()).isEqualByComparingTo("0.0500");
        assertThat(savedData.get("defaultServiceFeeRate").decimalValue()).isEqualByComparingTo("0.0200");
        assertThat(savedData.get("minWithdrawalAmount").decimalValue()).isEqualByComparingTo("10.00");
        assertThat(savedData.get("updatedBy").asText()).isEqualTo(OPERATOR);
        assertThat(scalarLong("SELECT configured FROM oms_settlement_config WHERE id=1")).isEqualTo(1);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_rate_log WHERE merchant_id=0 AND commission_rate=0.0500 "
                + "AND service_fee_rate=0.0200 AND operator='" + OPERATOR + "'")).isEqualTo(1);
    }

    @Test
    @DisplayName("P9-02：费率越界/两费率之和>1/最低提现额为负/小数位超限一律 400 SETTLEMENT_CONFIG_INVALID 且不改库")
    void configValidationRejectsInvalidValues() throws Exception {
        putJson("/admin/merchant/settlement/config",
                "{\"defaultCommissionRate\":0.05,\"defaultServiceFeeRate\":0.02,\"minWithdrawalAmount\":1.00}");
        String[] badBodies = {
                "{\"defaultCommissionRate\":-0.01}",
                "{\"defaultCommissionRate\":1.01}",
                "{\"defaultServiceFeeRate\":0.96}",           // 0.05 + 0.96 > 1
                "{\"minWithdrawalAmount\":-1}",
                "{\"defaultCommissionRate\":0.05555}",        // 超过 4 位小数
        };
        for (String bad : badBodies) {
            MvcResult r = putJson("/admin/merchant/settlement/config", bad);
            JsonNode b = body(r);
            assertThat(b.get("code").asLong()).as("body=%s", bad).isEqualTo(400);
            assertThat(b.get("message").asText()).startsWith("SETTLEMENT_CONFIG_INVALID");
        }
        assertThat(scalarString("SELECT CONCAT(default_commission_rate,'/',default_service_fee_rate,'/',min_withdrawal_amount) "
                + "FROM oms_settlement_config WHERE id=1")).isEqualTo("0.0500/0.0200/1.00");
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_rate_log WHERE merchant_id=0")).isEqualTo(1);
    }

    @Test
    @DisplayName("P9-02：改全局默认时复核所有覆盖商家，任一商家生效两费率之和>1 整次拒绝")
    void globalUpdateRechecksMerchantOverrides() throws Exception {
        putJson("/admin/merchant/settlement/config",
                "{\"defaultCommissionRate\":0.30,\"defaultServiceFeeRate\":0.20,\"minWithdrawalAmount\":1.00}");
        // MERCHANT_B 覆盖 service_fee_rate=0.60：全局佣金 0.30 时生效之和 0.90 合法
        MvcResult viewB = getJson("/admin/merchant/settlement/rate/" + MERCHANT_B);
        assertThat(body(viewB).get("data").get("effectiveCommissionRate").decimalValue()).isEqualByComparingTo("0.3000");
        assertThat(body(viewB).get("data").get("effectiveServiceFeeRate").decimalValue()).isEqualByComparingTo("0.6000");

        // 改成 0.50/0.20 ⇒ B 生效 0.50+0.60=1.10 > 1 ⇒ 整次拒绝
        MvcResult rejected = putJson("/admin/merchant/settlement/config",
                "{\"defaultCommissionRate\":0.50,\"defaultServiceFeeRate\":0.20}");
        assertThat(body(rejected).get("code").asLong()).isEqualTo(400);
        assertThat(body(rejected).get("message").asText()).startsWith("SETTLEMENT_CONFIG_INVALID");
        assertThat(scalarString("SELECT CONCAT(default_commission_rate,'/',default_service_fee_rate) "
                + "FROM oms_settlement_config WHERE id=1")).isEqualTo("0.3000/0.2000");

        // 改成 0.40/0.20 ⇒ B 生效 1.00 合法
        MvcResult accepted = putJson("/admin/merchant/settlement/config",
                "{\"defaultCommissionRate\":0.40,\"defaultServiceFeeRate\":0.20}");
        assertThat(body(accepted).get("code").asLong()).isEqualTo(200);
        assertThat(body(accepted).get("data").get("defaultCommissionRate").decimalValue()).isEqualByComparingTo("0.4000");
    }

    @Test
    @DisplayName("P9-03/P9-04：单商家覆盖可只设一个、缺省不改、clear 布尔清覆盖；非法/缺商家拒绝")
    void merchantRateOverrideSemantics() throws Exception {
        putJson("/admin/merchant/settlement/config",
                "{\"defaultCommissionRate\":0.05,\"defaultServiceFeeRate\":0.02,\"minWithdrawalAmount\":1.00}");

        JsonNode base = body(getJson("/admin/merchant/settlement/rate/" + MERCHANT_A)).get("data");
        assertThat(base.get("commissionRate").isNull()).isTrue();
        assertThat(base.get("serviceFeeRate").isNull()).isTrue();
        assertThat(base.get("effectiveCommissionRate").decimalValue()).isEqualByComparingTo("0.0500");
        assertThat(base.get("effectiveServiceFeeRate").decimalValue()).isEqualByComparingTo("0.0200");

        // 只设佣金率，服务费继承全局
        JsonNode setCommission = body(putJson("/admin/merchant/settlement/rate/" + MERCHANT_A,
                "{\"commissionRate\":0.08}")).get("data");
        assertThat(setCommission.get("commissionRate").decimalValue()).isEqualByComparingTo("0.0800");
        assertThat(setCommission.get("serviceFeeRate").isNull()).isTrue();
        assertThat(setCommission.get("effectiveCommissionRate").decimalValue()).isEqualByComparingTo("0.0800");
        assertThat(setCommission.get("effectiveServiceFeeRate").decimalValue()).isEqualByComparingTo("0.0200");

        // 再设服务费率，不传的佣金率保持覆盖值
        JsonNode setFee = body(putJson("/admin/merchant/settlement/rate/" + MERCHANT_A,
                "{\"serviceFeeRate\":0.01,\"remark\":\"只调服务费\"}")).get("data");
        assertThat(setFee.get("commissionRate").decimalValue()).isEqualByComparingTo("0.0800");
        assertThat(setFee.get("serviceFeeRate").decimalValue()).isEqualByComparingTo("0.0100");

        // 清佣金覆盖回全局默认
        JsonNode clearedCommission = body(putJson("/admin/merchant/settlement/rate/" + MERCHANT_A,
                "{\"clearCommissionRate\":true}")).get("data");
        assertThat(clearedCommission.get("commissionRate").isNull()).isTrue();
        assertThat(clearedCommission.get("serviceFeeRate").decimalValue()).isEqualByComparingTo("0.0100");
        assertThat(clearedCommission.get("effectiveCommissionRate").decimalValue()).isEqualByComparingTo("0.0500");

        // 清服务费覆盖回全局默认
        JsonNode clearedFee = body(putJson("/admin/merchant/settlement/rate/" + MERCHANT_A,
                "{\"clearServiceFeeRate\":true}")).get("data");
        assertThat(clearedFee.get("serviceFeeRate").isNull()).isTrue();
        assertThat(clearedFee.get("effectiveServiceFeeRate").decimalValue()).isEqualByComparingTo("0.0200");

        // 生效两费率之和 > 1（全局 0.05 + 覆盖 0.96）拒绝
        MvcResult tooHigh = putJson("/admin/merchant/settlement/rate/" + MERCHANT_A, "{\"serviceFeeRate\":0.96}");
        assertThat(body(tooHigh).get("code").asLong()).isEqualTo(400);
        assertThat(body(tooHigh).get("message").asText()).startsWith("SETTLEMENT_CONFIG_INVALID");

        // 同一字段既设又清、费率越界、负费率都拒绝
        for (String bad : List.of("{\"commissionRate\":0.01,\"clearCommissionRate\":true}",
                "{\"commissionRate\":1.01}", "{\"serviceFeeRate\":-0.01}")) {
            MvcResult r = putJson("/admin/merchant/settlement/rate/" + MERCHANT_A, bad);
            assertThat(body(r).get("code").asLong()).as("body=%s", bad).isEqualTo(400);
        }
        assertThat(scalarString("SELECT IFNULL(commission_rate,'NULL') FROM ums_merchant WHERE id=" + MERCHANT_A)).isEqualTo("NULL");
        assertThat(scalarString("SELECT IFNULL(service_fee_rate,'NULL') FROM ums_merchant WHERE id=" + MERCHANT_A)).isEqualTo("NULL");

        // 不存在的商家 → 404 SETTLEMENT_NOT_FOUND
        MvcResult missing = getJson("/admin/merchant/settlement/rate/999999");
        assertThat(body(missing).get("code").asLong()).isEqualTo(404);
        assertThat(body(missing).get("message").asText()).startsWith("SETTLEMENT_NOT_FOUND");
        MvcResult missingPut = putJson("/admin/merchant/settlement/rate/999999", "{\"commissionRate\":0.01}");
        assertThat(body(missingPut).get("code").asLong()).isEqualTo(404);

        // 每次成功修改都落一条记录（1 次全局 + 4 次商家覆盖修改 = 5 条；被拒请求不落）
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_rate_log WHERE merchant_id=0")).isEqualTo(1);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_rate_log WHERE merchant_id=" + MERCHANT_A)).isEqualTo(4);
    }

    @Test
    @DisplayName("P9-05：费率变更记录按商家筛选并按时间倒序分页")
    void rateHistoryFilterAndPaging() throws Exception {
        putJson("/admin/merchant/settlement/config",
                "{\"defaultCommissionRate\":0.05,\"defaultServiceFeeRate\":0.02,\"minWithdrawalAmount\":1.00}");
        putJson("/admin/merchant/settlement/rate/" + MERCHANT_A, "{\"commissionRate\":0.08,\"remark\":\"第一次\"}");
        putJson("/admin/merchant/settlement/rate/" + MERCHANT_A, "{\"commissionRate\":0.09,\"remark\":\"第二次\"}");

        JsonNode page = body(getJson("/admin/merchant/settlement/rate-history?merchantId=" + MERCHANT_A + "&pageSize=1&pageNum=1")).get("data");
        assertThat(page.get("total").asLong()).isEqualTo(2);
        assertThat(page.get("list").size()).isEqualTo(1);
        assertThat(page.get("list").get(0).get("merchantId").asLong()).isEqualTo(MERCHANT_A);
        assertThat(page.get("list").get(0).get("commissionRate").decimalValue()).isEqualByComparingTo("0.0900");
        assertThat(page.get("list").get(0).get("remark").asText()).isEqualTo("第二次");

        JsonNode all = body(getJson("/admin/merchant/settlement/rate-history?pageSize=10&pageNum=1")).get("data");
        assertThat(all.get("total").asLong()).isEqualTo(3);
    }

    @Test
    @DisplayName("鉴权：无平台登录态 401；商家令牌访问平台结算接口 403 MERCHANT_REALM_FORBIDDEN")
    void authGuard() throws Exception {
        MvcResult anonymous = mockMvc.perform(get("/admin/merchant/settlement/config")).andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);

        String merchantToken = StpMerchantUtil.stpLogic.createLoginSession(995_301L);
        MvcResult crossRealm = mockMvc.perform(get("/admin/merchant/settlement/config")
                .header("Authorization", "Bearer " + merchantToken)).andReturn();
        assertThat(crossRealm.getResponse().getStatus()).isEqualTo(403);
        assertThat(body(crossRealm).get("code").asLong()).isEqualTo(403);
        assertThat(body(crossRealm).get("message").asText()).startsWith("MERCHANT_REALM_FORBIDDEN");
        StpMerchantUtil.stpLogic.logoutByTokenValue(merchantToken);
    }
}
