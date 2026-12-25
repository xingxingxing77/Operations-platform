package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.merchant.settlement.dto.SettlementRunResult;
import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementSweepService;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B-MT9-2b 结算引擎（扫描/入账/冲减/幂等/游标/守卫）。
 *
 * <p>夹具号段 995_4xx/6xx/7xx/9xx（与 B-MT9-1 的 995_1xx/2xx 错开），@BeforeEach/@AfterEach 删净；
 * 只起 MySQL/Redis/MinIO 夹具，不真起结算扫描定时任务（mall.settlement.sweep.enabled=false）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token={{SECRET_mt92b}}",
        "mall.settlement.sweep.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
class MerchantSettlementIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MERCHANT_A = 995_401L;
    private static final long MERCHANT_B = 995_402L;
    private static final long MERCHANT_C = 995_403L;
    private static final long MERCHANT_D = 995_404L;
    private static final long ADMIN_ID = 998_999_301L;
    private static final String OPERATOR = "it-mt9b-operator";

    @Autowired
    private MerchantSettlementSweepService sweepService;
    @Autowired
    private MockMvc mockMvc;

    private String adminToken;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> "it-mt9b-" + UUID.randomUUID());
    }

    @BeforeEach
    void setUp() throws Exception {
        clean();
        exec("INSERT INTO ums_merchant (id, merchant_no, name, status, create_time, update_time) VALUES "
                + "(" + MERCHANT_A + ",'IT-MT9B-A','IT 结算A',1,NOW(),NOW()),"
                + "(" + MERCHANT_B + ",'IT-MT9B-B','IT 结算B',1,NOW(),NOW()),"
                + "(" + MERCHANT_C + ",'IT-MT9B-C','IT 结算C',1,NOW(),NOW()),"
                + "(" + MERCHANT_D + ",'IT-MT9B-D','IT 结算D',1,NOW(),NOW())");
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
        exec("DELETE FROM oms_merchant_balance_ledger WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + "," + MERCHANT_D + ")",
                "DELETE FROM oms_merchant_settlement_adjust WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + "," + MERCHANT_D + ")",
                "DELETE FROM oms_merchant_settlement WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + "," + MERCHANT_D + ")",
                "DELETE FROM oms_merchant_balance WHERE merchant_id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + "," + MERCHANT_D + ")",
                "DELETE FROM oms_merchant_rate_log WHERE merchant_id IN (0," + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + "," + MERCHANT_D + ")",
                "DELETE FROM oms_settlement_config WHERE id=1",
                "DELETE FROM oms_order_return_apply WHERE id BETWEEN 995900 AND 995999",
                "DELETE FROM oms_order_item WHERE id BETWEEN 995700 AND 995799",
                "DELETE FROM oms_sub_order WHERE id BETWEEN 995600 AND 995699",
                "DELETE FROM ums_merchant WHERE id IN (" + MERCHANT_A + "," + MERCHANT_B + "," + MERCHANT_C + "," + MERCHANT_D + ")");
    }

    private static void exec(String... sqls) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            for (String sql : sqls) {
                s.execute(sql);
            }
        }
    }

    private static void setConfig(String commissionRate, String serviceFeeRate, int configured) throws Exception {
        exec("DELETE FROM oms_settlement_config WHERE id=1",
                "INSERT INTO oms_settlement_config (id, default_commission_rate, default_service_fee_rate, "
                        + "min_withdrawal_amount, configured, settle_cursor, reversal_cursor, create_time, update_time) VALUES "
                        + "(1," + commissionRate + "," + serviceFeeRate + ",1.00," + configured + ",0,0,NOW(),NOW())");
    }

    private static void subOrder(long id, long parentOrderId, long merchantId, int status, String total,
                                 String promotion, String freight, int legacy) throws Exception {
        exec("INSERT INTO oms_sub_order (id, parent_order_id, sub_order_sn, merchant_id, status, total_amount, pay_amount,"
                + " freight_amount, promotion_amount, coupon_amount, integration_amount, discount_amount, refund_status, legacy,"
                + " create_time, update_time) VALUES (" + id + "," + parentOrderId + ",'SN" + id + "'," + merchantId + ","
                + status + "," + total + "," + total + "," + freight + "," + promotion + ",0,0,0,0," + legacy + ",NOW(),NOW())");
    }

    private static void item(long id, long subOrderId, String price, int qty, String promotion,
                             String coupon, String integration, String real) throws Exception {
        exec("INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_attr, product_pic,"
                + " product_price, product_quantity, promotion_amount, coupon_amount, integration_amount, real_amount, sub_order_id)"
                + " VALUES (" + id + ",995501,'IT-MT9B'," + (id + 100000) + ",'IT 商品','红','',"
                + price + "," + qty + "," + promotion + "," + coupon + "," + integration + "," + real + "," + subOrderId + ")");
    }

    private static void apply(long id, long subOrderId, long merchantId, Long orderItemId, int qty,
                              String returnAmount, String freightRefund, int status, Integer refundStatus) throws Exception {
        exec("INSERT INTO oms_order_return_apply (id, order_id, order_sn, member_username, product_id, product_name,"
                + " product_count, return_amount, freight_refund_amount, status, sub_order_id, merchant_id, order_item_id,"
                + " return_quantity, refund_request_no, refund_status, create_time) VALUES (" + id + ",995501,'IT-MT9B',"
                + "'it_mt9b_member',1995311,'IT 商品'," + qty + "," + returnAmount + "," + freightRefund + "," + status + ","
                + subOrderId + "," + merchantId + "," + (orderItemId == null ? "NULL" : orderItemId) + "," + qty
                + ",'REQ-" + id + "'," + (refundStatus == null ? "NULL" : refundStatus) + ",NOW())");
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

    private static BigDecimal balance(String merchantIdExpr) throws Exception {
        return new BigDecimal(scalarString("SELECT available_amount FROM oms_merchant_balance WHERE merchant_id=" + merchantIdExpr));
    }

    @Test
    @DisplayName("可结算判定：仅 status=3、merchant_id>0、legacy=0、无处理中售后的子单入账；重复扫描幂等")
    void settlesOnlyEligibleSubOrdersAndIsIdempotent() throws Exception {
        setConfig("0.0500", "0.0200", 1);
        // 可结算
        subOrder(995601, 995501, MERCHANT_A, 3, "100.00", "0.00", "0.00", 0);
        // 不可结算：status=2 / legacy=1 / merchant_id=0 / 处理中售后(status 0) / 已完成但退款失败(refund_status=2)
        subOrder(995602, 995502, MERCHANT_B, 2, "100.00", "0.00", "0.00", 0);
        subOrder(995603, 995503, MERCHANT_A, 3, "100.00", "0.00", "0.00", 1);
        subOrder(995604, 995504, 0L, 3, "100.00", "0.00", "0.00", 0);
        subOrder(995605, 995505, MERCHANT_A, 3, "100.00", "0.00", "0.00", 0);
        apply(995901, 995605, MERCHANT_A, null, 1, "10.00", "0.00", 0, null);
        subOrder(995606, 995506, MERCHANT_A, 3, "100.00", "0.00", "0.00", 0);
        apply(995902, 995606, MERCHANT_A, null, 1, "10.00", "0.00", 2, 2);
        // 可结算：C 的已拒绝售后不阻断
        subOrder(995607, 995507, MERCHANT_C, 3, "50.00", "0.00", "0.00", 0);
        apply(995903, 995607, MERCHANT_C, null, 1, "10.00", "0.00", 3, null);

        SettlementRunResult first = sweepService.sweep(50);
        assertThat(first.getSettledCount()).isEqualTo(2);
        assertThat(first.getSkippedCount()).isZero();
        assertThat(first.getReversedCount()).isZero();

        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_settlement WHERE sub_order_id IN (995602,995603,995604,995605,995606)"))
                .isZero();
        assertThat(scalarString("SELECT CONCAT(merchant_gross_amount,'/',commission_amount,'/',service_fee_amount,'/',settled_amount,'/',status) "
                + "FROM oms_merchant_settlement WHERE sub_order_id=995601")).isEqualTo("100.00/5.00/2.00/93.00/1");
        assertThat(balance(String.valueOf(MERCHANT_A))).isEqualByComparingTo("93.00");
        assertThat(scalarString("SELECT CONCAT(entry_type,'/',biz_no,'/',amount) FROM oms_merchant_balance_ledger WHERE merchant_id=" + MERCHANT_A))
                .isEqualTo("SETTLE/SETTLE:995601/93.00");
        assertThat(scalarString("SELECT CONCAT(merchant_gross_amount,'/',commission_amount,'/',service_fee_amount,'/',settled_amount) "
                + "FROM oms_merchant_settlement WHERE sub_order_id=995607")).isEqualTo("50.00/2.50/1.00/46.50");
        assertThat(balance(String.valueOf(MERCHANT_C))).isEqualByComparingTo("46.50");

        // 重复扫描：不重复入账
        SettlementRunResult second = sweepService.sweep(50);
        assertThat(second.getSettledCount()).isZero();
        assertThat(balance(String.valueOf(MERCHANT_A))).isEqualByComparingTo("93.00");
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_balance_ledger WHERE merchant_id=" + MERCHANT_A)).isEqualTo(1);
    }

    @Test
    @DisplayName("三店混购示例：结算 A/B/C 后 A 部分退冲减，余额合计 306.67 逐分对上")
    void threeStoreWorkedExampleThroughEngine() throws Exception {
        setConfig("0.0500", "0.0200", 1);
        subOrder(995611, 995501, MERCHANT_A, 3, "200.00", "10.00", "4.55", 0);
        subOrder(995612, 995501, MERCHANT_B, 3, "80.00", "0.00", "1.93", 0);
        subOrder(995613, 995501, MERCHANT_C, 3, "150.00", "6.00", "3.52", 0);
        item(995711, 995611, "100.00", 2, "5.00", "4.55", "2.00", "88.45");

        SettlementRunResult settle = sweepService.sweep(50);
        assertThat(settle.getSettledCount()).isEqualTo(3);
        assertThat(balance(String.valueOf(MERCHANT_A))).isEqualByComparingTo("181.25");
        assertThat(balance(String.valueOf(MERCHANT_B))).isEqualByComparingTo("76.33");
        assertThat(balance(String.valueOf(MERCHANT_C))).isEqualByComparingTo("137.44");

        // A 退 1 件 A1（部分退款 88.45，平台补贴 6.55，gross 95）
        apply(995911, 995611, MERCHANT_A, 995711L, 1, "88.45", "0.00", 2, 1);
        SettlementRunResult reverse = sweepService.sweep(50);
        assertThat(reverse.getReversedCount()).isEqualTo(1);
        assertThat(scalarString("SELECT CONCAT(reversed_gross_amount,'/',reversed_commission_amount,'/',reversed_service_fee_amount,'/',reversed_net_amount,'/',status) "
                + "FROM oms_merchant_settlement WHERE sub_order_id=995611")).isEqualTo("95.00/4.75/1.90/88.35/1");
        assertThat(balance(String.valueOf(MERCHANT_A))).isEqualByComparingTo("92.90");
        assertThat(scalarString("SELECT CONCAT(entry_type,'/',biz_no,'/',amount,'/',gross_amount,'/',commission_amount,'/',service_fee_amount) "
                + "FROM oms_merchant_balance_ledger WHERE return_apply_id=995911"))
                .isEqualTo("REFUND_REVERSAL/REFUND:995911/-88.35/95.00/4.75/1.90");
        assertThat(balance(String.valueOf(MERCHANT_A)).add(balance(String.valueOf(MERCHANT_B)))
                .add(balance(String.valueOf(MERCHANT_C)))).isEqualByComparingTo("306.67");
        // 重复扫描不再冲减
        assertThat(sweepService.sweep(50).getReversedCount()).isZero();
        assertThat(balance(String.valueOf(MERCHANT_A))).isEqualByComparingTo("92.90");
    }

    @Test
    @DisplayName("结算前已成功退款：净额结算并写 PRE_SETTLE；全退无可结算写 status=3 不入账")
    void preSettlementRefundsNetOutAndFullRefundWritesZeroRow() throws Exception {
        setConfig("0.0500", "0.0200", 1);
        // 全退：商品 50 + 运费 5 = 55，两笔成功退款覆盖全部明细
        subOrder(995621, 995521, MERCHANT_D, 3, "50.00", "0.00", "5.00", 0);
        item(995721, 995621, "20.00", 1, "0.00", "0.00", "0.00", "20.00");
        item(995722, 995621, "30.00", 1, "0.00", "0.00", "0.00", "30.00");
        apply(995921, 995621, MERCHANT_D, 995721L, 1, "20.00", "0.00", 2, 1);
        apply(995922, 995621, MERCHANT_D, 995722L, 1, "35.00", "5.00", 2, 1);
        // 部分退：退 1 件 30，剩余 gross 25 / 商品基数 20 → 净额 25-1.00-0.40=23.60
        subOrder(995622, 995522, MERCHANT_A, 3, "50.00", "0.00", "5.00", 0);
        item(995723, 995622, "30.00", 1, "0.00", "0.00", "0.00", "30.00");
        item(995724, 995622, "20.00", 1, "0.00", "0.00", "0.00", "20.00");
        apply(995923, 995622, MERCHANT_A, 995723L, 1, "30.00", "0.00", 2, 1);

        SettlementRunResult result = sweepService.sweep(50);
        assertThat(result.getSettledCount()).isEqualTo(2);
        assertThat(scalarString("SELECT CONCAT(merchant_gross_amount,'/',goods_base_amount,'/',commission_amount,'/',service_fee_amount,'/',settled_amount,'/',status) "
                + "FROM oms_merchant_settlement WHERE sub_order_id=995621")).isEqualTo("0.00/0.00/0.00/0.00/0.00/3");
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_balance WHERE merchant_id=" + MERCHANT_D)).isZero();
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_settlement_adjust WHERE sub_order_id=995621 AND phase='PRE_SETTLE'"))
                .isEqualTo(2);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_balance_ledger WHERE merchant_id=" + MERCHANT_D)).isZero();

        assertThat(scalarString("SELECT CONCAT(merchant_gross_amount,'/',goods_base_amount,'/',commission_amount,'/',service_fee_amount,'/',settled_amount) "
                + "FROM oms_merchant_settlement WHERE sub_order_id=995622")).isEqualTo("25.00/20.00/1.00/0.40/23.60");
        assertThat(balance(String.valueOf(MERCHANT_A))).isEqualByComparingTo("23.60");
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_settlement_adjust WHERE sub_order_id=995622 AND phase='PRE_SETTLE'"))
                .isEqualTo(1);
        // 全退行不会再被扫描入账，也不会产生冲减
        assertThat(sweepService.sweep(50).getSettledCount()).isZero();
        assertThat(sweepService.sweep(50).getReversedCount()).isZero();
    }

    @Test
    @DisplayName("退款冲减：负余额允许、全退置 status=2、目标小于已冲时 delta 取 0 不倒扣")
    void reversalNegativeBalanceFullStatusAndDeltaFloor() throws Exception {
        setConfig("0.0500", "0.0200", 1);
        // N：10 元入账净额 9.30；人为把余额调 0 模拟已提现，随后全退 10 元 → 净冲减 9.30 → 可用 -9.30
        subOrder(995631, 995531, MERCHANT_A, 3, "10.00", "0.00", "0.00", 0);
        item(995731, 995631, "10.00", 1, "0.00", "0.00", "0.00", "10.00");
        // D：100 元入账净额 93；手工把已冲佣金/服务费设成全额（模拟已冲超过目标）→ 再退一件 50 元只冲 gross，delta=0
        subOrder(995632, 995532, MERCHANT_B, 3, "100.00", "0.00", "0.00", 0);
        item(995732, 995632, "50.00", 1, "0.00", "0.00", "0.00", "50.00");
        // E：100 元入账净额 93；结算后全退 100 → 净冲减 93，status=2，余额 0
        subOrder(995633, 995533, MERCHANT_C, 3, "100.00", "0.00", "0.00", 0);
        item(995733, 995633, "100.00", 1, "0.00", "0.00", "0.00", "100.00");
        assertThat(sweepService.sweep(50).getSettledCount()).isEqualTo(3);

        exec("UPDATE oms_merchant_balance SET available_amount=0.00 WHERE merchant_id=" + MERCHANT_A,
                "UPDATE oms_merchant_settlement SET reversed_commission_amount=5.00, reversed_service_fee_amount=2.00 WHERE sub_order_id=995632");
        apply(995931, 995631, MERCHANT_A, 995731L, 1, "10.00", "0.00", 2, 1);
        apply(995932, 995632, MERCHANT_B, 995732L, 1, "50.00", "0.00", 2, 1);
        apply(995933, 995633, MERCHANT_C, 995733L, 1, "100.00", "0.00", 2, 1);

        SettlementRunResult reverse = sweepService.sweep(50);
        assertThat(reverse.getReversedCount()).isEqualTo(3);

        // N：余额变负
        assertThat(balance(String.valueOf(MERCHANT_A))).isEqualByComparingTo("-9.30");
        assertThat(scalarString("SELECT CONCAT(available_amount,'/',total_reversed_amount) FROM oms_merchant_balance WHERE merchant_id=" + MERCHANT_A))
                .isEqualTo("-9.30/9.30");

        // D：delta 0，净冲减 = gross 50；已冲佣金/服务费保持 5/2
        assertThat(scalarString("SELECT CONCAT(reversed_gross_amount,'/',reversed_commission_amount,'/',reversed_service_fee_amount,'/',reversed_net_amount) "
                + "FROM oms_merchant_settlement WHERE sub_order_id=995632")).isEqualTo("50.00/5.00/2.00/50.00");
        assertThat(scalarString("SELECT CONCAT(reversed_commission_amount,'/',reversed_service_fee_amount,'/',net_reversal_amount) "
                + "FROM oms_merchant_settlement_adjust WHERE return_apply_id=995932")).isEqualTo("0.00/0.00/50.00");
        assertThat(balance(String.valueOf(MERCHANT_B))).isEqualByComparingTo("43.00");

        // E：全退 → status=2，余额归 0
        assertThat(scalarString("SELECT CONCAT(reversed_gross_amount,'/',reversed_commission_amount,'/',reversed_service_fee_amount,'/',reversed_net_amount,'/',status) "
                + "FROM oms_merchant_settlement WHERE sub_order_id=995633")).isEqualTo("100.00/5.00/2.00/93.00/2");
        assertThat(balance(String.valueOf(MERCHANT_C))).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("费率未配置守卫：configured=0 扫描抛 409；手动触发接口 body code 409，配置后返回统计")
    void configNotInitializedGuard() throws Exception {
        setConfig("0.0000", "0.0000", 0);
        assertThatThrownBy(() -> sweepService.sweep(null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("SETTLEMENT_CONFIG_NOT_INITIALIZED");

        MvcResult blocked = mockMvc.perform(post("/admin/merchant/settlement/run")
                .header("Authorization", "Bearer " + adminToken)).andReturn();
        JsonNode blockedBody = JSON.readTree(blocked.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(blockedBody.get("code").asLong()).isEqualTo(409);
        assertThat(blockedBody.get("message").asText()).startsWith("SETTLEMENT_CONFIG_NOT_INITIALIZED");

        setConfig("0.0500", "0.0200", 1);
        subOrder(995641, 995541, MERCHANT_A, 3, "10.00", "0.00", "0.00", 0);
        MvcResult ok = mockMvc.perform(post("/admin/merchant/settlement/run?limit=10")
                .header("Authorization", "Bearer " + adminToken)).andReturn();
        JsonNode okBody = JSON.readTree(ok.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(okBody.get("code").asInt()).isEqualTo(200);
        assertThat(okBody.get("data").get("settledCount").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("游标防饿死：坏数据低 id 单条失败不挡后面正常子单；回绕后重试坏数据")
    void cursorSkipsBadRowAndWraps() throws Exception {
        setConfig("0.0500", "0.0200", 1);
        subOrder(995651, 995551, MERCHANT_A, 3, "10.00", "0.00", "0.00", 0);
        // 低 id 坏数据：有成功退款但缺 order_item_id → 引擎抛异常跳过，不写结算行
        subOrder(995650, 995552, MERCHANT_A, 3, "10.00", "0.00", "0.00", 0);
        apply(995952, 995650, MERCHANT_A, null, 1, "5.00", "0.00", 2, 1);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_order_return_apply WHERE id=995952 AND sub_order_id=995650 "
                + "AND status=2 AND refund_status=1")).isEqualTo(1);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_sub_order s WHERE s.id IN (995650,995651) "
                + "AND NOT EXISTS (SELECT 1 FROM oms_order_return_apply a WHERE a.sub_order_id=s.id "
                + "AND (a.status IN (0,1) OR (a.status=2 AND (a.refund_status IS NULL OR a.refund_status<>1))))")).isEqualTo(2);

        SettlementRunResult run1 = sweepService.sweep(1);
        assertThat(run1.getSettledCount()).isZero();
        assertThat(run1.getSkippedCount()).isEqualTo(1);
        assertThat(scalarLong("SELECT settle_cursor FROM oms_settlement_config WHERE id=1")).isEqualTo(995650L);

        SettlementRunResult run2 = sweepService.sweep(1);
        assertThat(run2.getSettledCount()).isEqualTo(1);
        assertThat(run2.getSkippedCount()).isZero();
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_settlement WHERE sub_order_id=995651")).isEqualTo(1);
        assertThat(scalarLong("SELECT settle_cursor FROM oms_settlement_config WHERE id=1")).isEqualTo(995651L);

        // 到末尾无候选 → 游标回绕 0
        SettlementRunResult run3 = sweepService.sweep(1);
        assertThat(run3.getSettledCount()).isZero();
        assertThat(scalarLong("SELECT settle_cursor FROM oms_settlement_config WHERE id=1")).isZero();

        // 回绕后重试坏数据（仍跳过）
        SettlementRunResult run4 = sweepService.sweep(1);
        assertThat(run4.getSkippedCount()).isEqualTo(1);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_merchant_settlement WHERE sub_order_id=995650")).isZero();
    }
}
