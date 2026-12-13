package com.dev.mall.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 修复计划 dry-run 端到端（P6-1）：真夹具库 + 真路由 + 登录态。
 *
 * <p>验证四件事：① 支持动作（close_paid_order）⇒ before 照实读现库行 + after=契约目标态(status=4)
 * + 影响行数=同 CAS WHERE 的现数（1）；② 未登记动作 ⇒ supported=false + 原因（诚实降级，⛔ 冒充）；
 * ③ 计划不存在 ⇒ 404；④ 参数越界（expect_status∉{1,2}）⇒ 409 DRY_RUN_PARAMS_INVALID。
 *
 * <p>只读硬约束由变异证明背书（把预览改成写 ⇒ 红后还原）；夹具用 996_7xx 号段，
 * plan_active 唯一键靠 incident_id=996701 隔离，用完删净。
 */
@Tag("integration")
@ActiveProfiles("it")
@Import(AdminItAuthSeam.class)
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.ops.repair.precheck-secret=it-p61-dryrun-precheck-placeholder-not-a-secret",
        "mall.internal.token=it-p61-dryrun-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@DisplayName("P6-1 POST /ops/repair-plans/{id}/dry-run（只读影响预览）")
class OpsRepairDryRunIT {

    private static final String PATH = "/ops/repair-plans";
    private static final String TEST_ONLY_JWT_SECRET = "it-p61-dryrun-" + UUID.randomUUID();

    private static final long ORDER_ID = 996_711L;
    private static final long INCIDENT_ID = 996_701L;
    private static final long PLAN_CLOSE = 996_771L;
    private static final long PLAN_UNSUPPORTED = 996_772L;
    private static final long PLAN_BAD_PARAMS = 996_773L;
    private static final long PLAN_RECEIVE = 996_774L;
    private static final long PLAN_PAYMENT = 996_775L;
    private static final long PLAN_REFUND = 996_776L;
    private static final long PLAN_HANDLE = 996_777L;
    private static final long PLAN_STOCK = 996_778L;
    private static final long PLAN_DELTA = 996_779L;
    private static final long APPLY_ID = 996_791L;
    private static final long SKU_ID = 996_781L;
    private static final long ITEM_ID = 996_792L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM ops_repair_plan WHERE id IN (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                PLAN_CLOSE, PLAN_UNSUPPORTED, PLAN_BAD_PARAMS,
                PLAN_RECEIVE, PLAN_PAYMENT, PLAN_REFUND, PLAN_HANDLE, PLAN_STOCK, PLAN_DELTA);
        jdbc.update("DELETE FROM oms_order_return_apply WHERE id = ?", APPLY_ID);
        jdbc.update("DELETE FROM oms_order_item WHERE id = ?", ITEM_ID);
        jdbc.update("DELETE FROM pms_sku_stock WHERE id = ?", SKU_ID);
        jdbc.update("DELETE FROM oms_order WHERE id = ?", ORDER_ID);
    }

    private void seedOrder(int status) {
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                        + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone)"
                        + " VALUES (?, 996702, 'IT-P61-DRYRUN-001', NOW(), ?, 2, 0, 1, 10.00, 10.00, 0, 0, 'IT-P61', '19900099611')",
                ORDER_ID, status);
    }

    private void seedPlan(long planId, String action, String paramsJson) {
        seedPlan(planId, action, paramsJson, 1);
    }

    /** 同一事件下版本号必须唯一（uk_ops_plan_version）、活动计划也必须唯一（uk_ops_plan_active）；多计划用例显式传不同事件和版本。 */
    private void seedPlan(long planId, String action, String paramsJson, int version) {
        seedPlan(planId, INCIDENT_ID, action, paramsJson, version);
    }

    private void seedPlan(long planId, long incidentId, String action, String paramsJson, int version) {
        jdbc.update("INSERT INTO ops_repair_plan (id, incident_id, version, action, preconditions, params, risk_level)"
                        + " VALUES (?, ?, ?, ?, JSON_ARRAY('status=2（已发货）'), CAST(? AS JSON), 2)",
                planId, incidentId, version, action, paramsJson);
    }

    private void seedReturnApply(int status) {
        jdbc.update("INSERT INTO oms_order_return_apply (id, order_id, status, refund_status, refund_trade_no)"
                + " VALUES (?, ?, ?, 0, NULL)", APPLY_ID, ORDER_ID, status);
    }

    private void seedSkuAndItem() {
        jdbc.update("INSERT INTO pms_sku_stock (id, sku_code, stock, lock_stock) VALUES (?, ?, 10, 0)",
                SKU_ID, "IT-P61-SKU");
        jdbc.update("INSERT INTO oms_order_item (id, order_id, product_sku_id, product_quantity)"
                + " VALUES (?, ?, ?, 3)", ITEM_ID, ORDER_ID, SKU_ID);
    }

    @Test
    @DisplayName("① 支持动作：before 读现库行 / after=契约目标态 status=4 / 影响行数=1 / **零写**（订单态不变+无执行审计行）")
    void supportedActionPreviewsBeforeAfterAndAffectedRows() throws Exception {
        seedOrder(1);
        seedPlan(PLAN_CLOSE, "close_paid_order",
                "{\"order_id\": " + ORDER_ID + ", \"expect_status\": 1}");

        mockMvc.perform(post(PATH + "/{planId}/dry-run", PLAN_CLOSE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.supported").value(true))
                .andExpect(jsonPath("$.data.readonly").value(true))
                .andExpect(jsonPath("$.data.where_contract").value("id = ? AND status = 1 AND delete_status = 0"))
                .andExpect(jsonPath("$.data.before.length()").value(1))
                .andExpect(jsonPath("$.data.before[0].status").value(1))
                .andExpect(jsonPath("$.data.after.status").value(4))
                .andExpect(jsonPath("$.data.affected_rows_estimate").value(1));

        // 只读硬证据：dry-run 之后订单态一个比特没动、执行审计一行没落
        Integer statusAfter = jdbc.queryForObject(
                "SELECT status FROM oms_order WHERE id = ?", Integer.class, ORDER_ID);
        Integer executionRows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id = ?", Integer.class, PLAN_CLOSE);
        org.assertj.core.api.Assertions.assertThat(statusAfter).as("⛔ dry-run 不许改订单态").isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(executionRows).as("⛔ dry-run 不许落执行审计").isZero();
    }

    @Test
    @DisplayName("② 未登记动作 ⇒ supported=false + 原因（诚实降级，⛔ 冒充支持）")
    void unsupportedActionIsDeclaredHonestly() throws Exception {
        seedOrder(2);
        seedPlan(PLAN_UNSUPPORTED, "restore_order_visibility", "{\"order_id\": " + ORDER_ID + "}");

        mockMvc.perform(post(PATH + "/{planId}/dry-run", PLAN_UNSUPPORTED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.supported").value(false))
                .andExpect(jsonPath("$.data.reason").value(org.hamcrest.Matchers.containsString("未登记 dry-run")));
    }

    @Test
    @DisplayName("③ 计划不存在 ⇒ 404 PLAN_NOT_FOUND")
    void unknownPlanIs404() throws Exception {
        mockMvc.perform(post(PATH + "/{planId}/dry-run", 996_799L))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    @Test
    @DisplayName("④ 参数越界（expect_status=5 ∉ {1,2}）⇒ 409 DRY_RUN_PARAMS_INVALID")
    void invalidExpectStatusIs409() throws Exception {
        seedOrder(1);
        seedPlan(PLAN_BAD_PARAMS, "close_paid_order",
                "{\"order_id\": " + ORDER_ID + ", \"expect_status\": 5}");

        mockMvc.perform(post(PATH + "/{planId}/dry-run", PLAN_BAD_PARAMS))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("DRY_RUN_PARAMS_INVALID")));
    }

    @Test
    @DisplayName("⑤其余六个支持动作：supported=true、固定夹具 before、契约 after、影响行数=1")
    void remainingSixActionsPreviewTheirContracts() throws Exception {
        // 1) 收货状态对账：订单 status=2 ⇒ after 3 + confirm_status=1
        seedOrder(2);
        seedPlan(PLAN_RECEIVE, PLAN_RECEIVE, "reconcile_receive_status", "{\"order_id\": " + ORDER_ID + "}", 2);
        mockMvc.perform(post(PATH + "/{planId}/dry-run", PLAN_RECEIVE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.supported").value(true))
                .andExpect(jsonPath("$.data.before.length()").value(1))
                .andExpect(jsonPath("$.data.before[0].status").value(2))
                .andExpect(jsonPath("$.data.after.status").value(3))
                .andExpect(jsonPath("$.data.after.confirm_status").value(1))
                .andExpect(jsonPath("$.data.affected_rows_estimate").value(1));

        // 2) 支付状态对账：订单 status=0 ⇒ after 1
        jdbc.update("UPDATE oms_order SET status = 0 WHERE id = ?", ORDER_ID);
        seedPlan(PLAN_PAYMENT, PLAN_PAYMENT, "reconcile_order_payment", "{\"order_id\": " + ORDER_ID + "}", 3);
        mockMvc.perform(post(PATH + "/{planId}/dry-run", PLAN_PAYMENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.supported").value(true))
                .andExpect(jsonPath("$.data.before.length()").value(1))
                .andExpect(jsonPath("$.data.before[0].status").value(0))
                .andExpect(jsonPath("$.data.after.status").value(1))
                .andExpect(jsonPath("$.data.affected_rows_estimate").value(1));

        // 3) 已批准退款：申请 status=2 且无退款单号 ⇒ after refund_status=1
        seedReturnApply(2);
        seedPlan(PLAN_REFUND, PLAN_REFUND, "execute_approved_refund", "{\"apply_id\": " + APPLY_ID + "}", 4);
        mockMvc.perform(post(PATH + "/{planId}/dry-run", PLAN_REFUND))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.supported").value(true))
                .andExpect(jsonPath("$.data.before.length()").value(1))
                .andExpect(jsonPath("$.data.before[0].status").value(2))
                .andExpect(jsonPath("$.data.after.refund_status").value(1))
                .andExpect(jsonPath("$.data.affected_rows_estimate").value(1));

        // 4) 退货处理：申请 status=0 ⇒ after status=1
        jdbc.update("UPDATE oms_order_return_apply SET status = 0 WHERE id = ?", APPLY_ID);
        seedPlan(PLAN_HANDLE, PLAN_HANDLE, "handle_return_apply", "{\"apply_id\": " + APPLY_ID + "}", 5);
        mockMvc.perform(post(PATH + "/{planId}/dry-run", PLAN_HANDLE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.supported").value(true))
                .andExpect(jsonPath("$.data.before.length()").value(1))
                .andExpect(jsonPath("$.data.before[0].status").value(0))
                .andExpect(jsonPath("$.data.after.status").value(1))
                .andExpect(jsonPath("$.data.affected_rows_estimate").value(1));

        // 5) 库存锁定账对账：在途 3 ⇒ after.lock_stock=3
        seedSkuAndItem();
        seedPlan(PLAN_STOCK, PLAN_STOCK, "reconcile_stock_lock_ledger", "{\"sku_id\": " + SKU_ID + "}", 6);
        mockMvc.perform(post(PATH + "/{planId}/dry-run", PLAN_STOCK))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.supported").value(true))
                .andExpect(jsonPath("$.data.before.length()").value(1))
                .andExpect(jsonPath("$.data.after.lock_stock").value(3))
                .andExpect(jsonPath("$.data.affected_rows_estimate").value(1));

        // 6) 订单库存差对账：before 是订单 + 明细 + 库存的联表行
        seedPlan(PLAN_DELTA, PLAN_DELTA, "reconcile_order_stock_delta", "{\"order_id\": " + ORDER_ID + "}", 7);
        mockMvc.perform(post(PATH + "/{planId}/dry-run", PLAN_DELTA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.supported").value(true))
                .andExpect(jsonPath("$.data.before.length()").value(1))
                .andExpect(jsonPath("$.data.before[0].sku_id").value(SKU_ID))
                .andExpect(jsonPath("$.data.before[0].quantity").value(3))
                .andExpect(jsonPath("$.data.after.lock_stock")
                        .value(org.hamcrest.Matchers.containsString("逐 sku")))
                .andExpect(jsonPath("$.data.affected_rows_estimate").value(1));
    }
}
