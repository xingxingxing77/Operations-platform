package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.repair.OpsRepairVerifier;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.sql.Timestamp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OpsRepairVerifier}（修复执行结果独立验证器）判定逻辑的单元测试，
 * 覆盖订单支付、秒杀库存、ES 同步重放、超时关单、库存锁定对账、可见性恢复、
 * 退货处理与退款各动作的判定项。
 *
 * <p>全程不起数据库、不跨服务：注入假的 {@link OpsRepairVerifier.Readings} 实现，
 * 把「怎么判定」与「从哪读数」解耦。每个用例只改动一个读数来源，断言对应判定项 fail
 * 而其余判定项不受影响，防止断言写成恒真而失去约束力。
 */
class OpsRepairVerifierTest {

    /** 可逐项注入的假 Readings 实现：默认值满足全部判定项，测试按需改动单个字段构造失败场景。 */
    static class Fake implements OpsRepairVerifier.Readings {
        Long status = 1L;
        Timestamp paymentTime = new Timestamp(System.currentTimeMillis());
        Integer payType = 1;
        long activeRefunds = 0L;
        long receipts = 1L;
        long audits = 1L;
        long unreturnedCoupons = 0L;
        boolean throwOnOrder = false;
        /** 秒杀库存对账判定项（S1/V6）默认全部通过；按需改动单个字段构造失败场景。 */
        Integer seckillRedis = 93;
        Integer seckillDb = 93;
        long seckillAudits = 1L;
        /** ES 同步失败重放判定项（E1/E2/V6）默认全部通过。 */
        long esSyncPending = 0L;
        /** 记录 E1 读数最后一次收到的 executionId，用于证明 PENDING 查询按本次执行取窗口，而非全局统计。 */
        long lastEsPendingExecutionId = -1L;
        java.util.List<Long> esResolved = java.util.List.of();
        java.util.Set<Long> esExisting = java.util.Set.of();
        /** 超时关单扫描判定项（W1/V6）默认全部通过：执行行 create_time 与窗宽都在，超时未关残余为 0。 */
        Timestamp executionCreateTime = new Timestamp(System.currentTimeMillis());
        Integer normalOrderOvertime = 60;
        long overdueUnclosed = 0L;

        @Override
        public Long orderStatus(long orderId) throws SQLException {
            if (throwOnOrder) {
                throw new SQLException("boom");
            }
            return status;
        }

        @Override
        public Timestamp paymentTime(long orderId) {
            return paymentTime;
        }

        @Override
        public Integer payType(long orderId) {
            return payType;
        }

        @Override
        public long activeRefundCount(long orderId) {
            return activeRefunds;
        }

        @Override
        public long receiptCount(String idempotencyKey) {
            return receipts;
        }

        @Override
        public long auditCount(long executionId) {
            return audits;
        }

        @Override
        public long unreturnedCouponCount(long orderId) {
            return unreturnedCoupons;
        }

        @Override
        public Integer seckillRedisRemaining(long seckillGoodsId) {
            return seckillRedis;
        }

        @Override
        public Integer seckillDbRemaining(long seckillGoodsId) {
            return seckillDb;
        }

        @Override
        public long seckillReconcileAuditCount(long seckillGoodsId) {
            return seckillAudits;
        }

        @Override
        public long esSyncPendingCount(long executionId) {
            lastEsPendingExecutionId = executionId;
            return esSyncPending;
        }

        @Override
        public java.util.List<Long> esSyncResolvedProductIds(long executionId) {
            return esResolved;
        }

        @Override
        public java.util.Set<Long> esExistingDocIds(java.util.List<Long> ids) {
            return esExisting;
        }

        @Override
        public Timestamp executionCreateTime(long executionId) {
            return executionCreateTime;
        }

        @Override
        public Integer normalOrderOvertime() {
            return normalOrderOvertime;
        }

        @Override
        public long overdueUnclosedOrderCount(Timestamp boundary) {
            return overdueUnclosed;
        }

        // ---- 库存锁定对账（reconcile_stock_lock_ledger）的三项读数 ----
        Integer stockLockValue = 3;
        long stockInflightValue = 3;
        Integer evidence98 = -24;
        Integer evidence102 = -8;

        @Override
        public Integer stockLockStock(long skuId) {
            return stockLockValue;
        }

        @Override
        public long stockInflight(long skuId) {
            return stockInflightValue;
        }

        @Override
        public Integer protectedEvidenceLockStock(long skuId) {
            if (skuId == 98L) {
                return evidence98;
            }
            return skuId == 102L ? evidence102 : null;
        }

        /** 该订单包含的商品 SKU 清单；默认为空，此时订单库存对账没有可判定对象。 */
        java.util.List<Long> orderSkus = java.util.List.of();

        @Override
        public java.util.List<Long> orderItemSkus(long orderId) {
            return orderSkus;
        }

        @Override
        public java.util.Map<String, Object> orderReceiveState(long orderId) {
            return null;   // 本测试不涉及收货状态判定项；返回 null 只为满足接口形状
        }

        // ---- 券配额对账（reconcile_coupon_quota）读数：默认满足（count+receive == 总量、history 对齐） ----
        java.util.Map<String, Object> couponQuota = java.util.Map.of(
                "count", 9L, "receive_count", 1L, "history_rows", 1L);

        @Override
        public java.util.Map<String, Object> couponQuotaState(long couponId) {
            return couponQuota;
        }

        // ---- 订单可见性恢复（restore_order_visibility）读数：默认已恢复（delete_status=0 且 status=1 进行中） ----
        java.util.Map<String, Object> visibility =
                java.util.Map.of("delete_status", 0L, "status", 1L);

        @Override
        public java.util.Map<String, Object> orderVisibilityState(long orderId) {
            return visibility;
        }

        // ---- 处理退货申请（handle_return_apply）读数：默认满足（status=1、handle_man=ops:7、金额 10 ≤ pay 10） ----
        java.util.Map<String, Object> returnApply = new java.util.LinkedHashMap<>(java.util.Map.of(
                "status", 1L, "handle_man", "ops:7",
                "return_amount", new java.math.BigDecimal("10.00"),
                "pay_amount", new java.math.BigDecimal("10.00")));

        @Override
        public java.util.Map<String, Object> returnApplyState(long applyId) {
            return returnApply;
        }

        // ---- 退款状态对账（reconcile_refund_status）读数：默认已收敛（refund_status=1 成功 + 幂等号在位） ----
        java.util.Map<String, Object> refundStatus = new java.util.LinkedHashMap<>(java.util.Map.of(
                "refund_status", 1L, "refund_trade_no", "RF995901-1"));

        @Override
        public java.util.Map<String, Object> refundStatusState(long applyId) {
            return refundStatus;
        }

        // ---- 执行已批准退款（execute_approved_refund）读数：默认成功（refund_status=1）且券已回退（order 995601 无未还券） ----
        java.util.Map<String, Object> refundExec = new java.util.LinkedHashMap<>(java.util.Map.of(
                "refund_status", 1L, "order_id", 995_601L));

        @Override
        public java.util.Map<String, Object> refundExecutionState(long applyId) {
            return refundExec;
        }
    }

    private OpsRepairVerifier.Result run(Fake f) {
        return new OpsRepairVerifier(f).verify(100L, 7L, "1:reconcile_order_payment:1");
    }

    private String passOf(OpsRepairVerifier.Result r, String id) {
        for (OpsRepairVerifier.InvariantReading ir : r.readings) {
            if (ir.invariantId.equals(id)) {
                return ir.pass;
            }
        }
        return null;
    }

    /** 基准正向场景：全部判定项通过时结论为 VERIFIED，且读数恰好包含 V1/V2/V4/V5/V6 五项。 */
    @Test
    void allInvariantsPassVerified() {
        OpsRepairVerifier.Result r = run(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        for (String id : new String[]{"V1", "V2", "V4", "V5", "V6"}) {
            assertEquals("pass", passOf(r, id), id);
        }
        assertEquals(5, r.readings.size());
    }

    @Test
    void v1FailsWhenStatusNotPaid() {
        Fake f = new Fake();
        f.status = 2L;
        OpsRepairVerifier.Result r = run(f);
        assertEquals("fail", passOf(r, "V1"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    @Test
    void v1FailsWhenPaymentTimeNull() {
        Fake f = new Fake();
        f.paymentTime = null;
        OpsRepairVerifier.Result r = run(f);
        assertEquals("fail", passOf(r, "V1"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    @Test
    void v2FailsWhenPayTypeUnknown() {
        Fake f = new Fake();
        f.payType = null;
        OpsRepairVerifier.Result r = run(f);
        assertEquals("fail", passOf(r, "V2"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    @Test
    void v4FailsWhenActiveRefundExists() {
        Fake f = new Fake();
        f.activeRefunds = 1L;
        OpsRepairVerifier.Result r = run(f);
        assertEquals("fail", passOf(r, "V4"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    @Test
    void v5FailsWhenReceiptMissing() {
        Fake f = new Fake();
        f.receipts = 0L;
        OpsRepairVerifier.Result r = run(f);
        assertEquals("fail", passOf(r, "V5"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    @Test
    void v5FailsWhenDuplicateReceipt() {
        Fake f = new Fake();
        f.receipts = 2L;
        OpsRepairVerifier.Result r = run(f);
        assertEquals("fail", passOf(r, "V5"));
    }

    /**
     * V6 只作读数留痕，不参与结论判定。
     *
     * <p>受理审计 exec:{id}:attempt:0 由执行入口在受理时必然写入，真链路上不会出现 audits=0，
     * 若断言「审计缺失即 FAILED」等于在约束一个不会发生的分支。因此这里钉住相反的行为：
     * 即使读数造出 0，结论也必须只由业务读数决定。
     */
    @Test
    void v6IsRecordedButDoesNotDecide() {
        Fake f = new Fake();
        f.audits = 0L;
        OpsRepairVerifier.Result r = run(f);
        assertEquals("fail", passOf(r, "V6"), "读数本身仍如实回照（0 行）");
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion,
                "V6 不参与判定：其余业务读数全过 ⇒ 仍是 VERIFIED（⛔ 拿恒真格当门槛）");
    }

    @Test
    void sqlExceptionInconclusive() {
        Fake f = new Fake();
        f.throwOnOrder = true;
        OpsRepairVerifier.Result r = run(f);
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, r.conclusion);
    }

    // ---------------- ES 同步失败重放与订单库存对账 ----------------

    /** E1 的 PENDING 读数必须按本次执行的 executionId 查询；全局 COUNT(*) 会把执行之后新欠的行也算进来。 */
    @Test
    void esPendingIsScopedToThisExecution() {
        Fake f = new Fake();
        new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_REPLAY_ES_SYNC_FAILURE, -1L, 42L, "1:replay_es_sync_failure:1");
        assertEquals(42L, f.lastEsPendingExecutionId,
                "E1 的读数口必须收到本次 executionId（全局口径会把执行之后新欠的行也算进来）");
    }

    /**
     * 进一步验证接线是否真的生效：esSyncPendingCount 收到的 executionId 必须被 SQL 真正使用，
     * 而不是收下就丢。只断言「调用时传了 id」不足以防住这一点，因此这里直接检查
     * OpsRepairVerifier 源码，确认查询体里引用了执行行表 ops_repair_execution。
     */
    @Test
    void esPendingQueryUsesTheExecutionWindow() throws Exception {
        // 工作目录可能是 mall-admin 模块目录（单模块运行）或仓库根（多模块聚合运行），两个候选路径都尝试，找不到时明确报错
        java.nio.file.Path target = null;
        for (java.nio.file.Path candidate : java.util.List.of(
                java.nio.file.Path.of("src/main/java/com/dev/mall/admin/ops/repair/OpsRepairVerifier.java"),
                java.nio.file.Path.of("mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairVerifier.java"))) {
            if (java.nio.file.Files.isRegularFile(candidate)) {
                target = candidate;
                break;
            }
        }
        assertTrue(target != null, "找不到 OpsRepairVerifier.java（cwd=" + java.nio.file.Path.of(".").toAbsolutePath() + "）");
        String src = java.nio.file.Files.readString(target, java.nio.charset.StandardCharsets.UTF_8);
        int head = src.indexOf("public long esSyncPendingCount(long executionId)");
        assertTrue(head >= 0, "找不到 esSyncPendingCount 实现（锚点过期，先量清楚新形状）");
        int end = src.indexOf("public List<Long> esSyncResolvedProductIds", head);
        String body = src.substring(head, end < 0 ? src.length() : end);
        assertTrue(body.contains("ops_repair_execution"),
                "E1 的 SQL 没引用执行行 ⇒ 又退回全局口径了（执行之后新欠的行会把 E1 永久压成 false）：" + body);
    }

    /**
     * 订单只包含证据 SKU（98/102）时，L1 的逐 SKU 比对一次都不会执行，
     * 此时结论必须是 INCONCLUSIVE：「没有可判定对象」不等于「账实相符」。
     */
    @Test
    void orderStockDeltaInconclusiveWhenOnlyEvidenceSkus() {
        Fake f = new Fake();
        f.orderSkus = java.util.List.of(98L, 102L);
        OpsRepairVerifier.Result r = new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_RECONCILE_ORDER_STOCK_DELTA, 100L, 7L, "1:reconcile_order_stock_delta:1");
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, r.conclusion);
        assertEquals("fail", passOf(r, "L1"));
    }

    /** 正向对照：存在可判定 SKU 且账实相符时，同一动作的结论是 VERIFIED（证明上一条测试的失败不是无条件发生的）。 */
    @Test
    void orderStockDeltaVerifiedWhenComparableSkuMatches() {
        Fake f = new Fake();
        f.orderSkus = java.util.List.of(98L, 201L);
        f.stockLockValue = 3;
        f.stockInflightValue = 3;
        OpsRepairVerifier.Result r = new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_RECONCILE_ORDER_STOCK_DELTA, 100L, 7L, "1:reconcile_order_stock_delta:1");
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals("pass", passOf(r, "L1"));
    }

    // ---------------- 超时关单扫描（run_timeout_cancel_sweep）：判定项 W1/V6 ----------------

    private OpsRepairVerifier.Result runSweep(Fake f) {
        return new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_RUN_TIMEOUT_CANCEL_SWEEP, -1L, 7L, "1:run_timeout_cancel_sweep:1");
    }

    /** 窗口内超时未关残余为 0 时，W1 与 V6 都 pass，结论为 VERIFIED。 */
    @Test
    void sweepVerifiedWhenNothingOverdueRemains() {
        OpsRepairVerifier.Result r = runSweep(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals(2, r.readings.size());
        assertEquals("pass", passOf(r, "W1"));
        assertEquals("pass", passOf(r, "V6"));
    }

    /** 超时残余 &gt; 0 时 W1 fail 而 V6 仍 pass（证明失败由 W1 引起而非审计项），结论为 FAILED。 */
    @Test
    void sweepFailsWhenOverdueRemains() {
        Fake f = new Fake();
        f.overdueUnclosed = 2L;
        OpsRepairVerifier.Result r = runSweep(f);
        assertEquals("fail", passOf(r, "W1"));
        assertEquals("pass", passOf(r, "V6"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /** 缺少时间边界（执行行读不到 create_time）或缺少窗宽时，结论为 INCONCLUSIVE，不得当作通过。 */
    @Test
    void sweepInconclusiveWhenBoundaryUnreadable() {
        Fake f = new Fake();
        f.executionCreateTime = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runSweep(f).conclusion);

        Fake g = new Fake();
        g.normalOrderOvertime = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runSweep(g).conclusion);
    }

    // ================= 库存锁定对账（reconcile_stock_lock_ledger）：判定项 L1/E =================

    private OpsRepairVerifier.Result runLedger(Fake f) {
        return new OpsRepairVerifier(f).verifyForAction(OpsRepairVerifier.ACTION_RECONCILE_STOCK_LOCK_LEDGER,
                110L, 9L, "9:reconcile_stock_lock_ledger:1");
    }

    /** 两项都通过时结论为 VERIFIED，且读数恰好只含 L1/E 两项（不能混入其他动作的判定项）。 */
    @Test
    void ledgerVerifiedWhenLockEqualsInflightAndEvidenceIntact() {
        OpsRepairVerifier.Result r = runLedger(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals(2, r.readings.size());
        assertEquals("pass", passOf(r, "L1"));
        assertEquals("pass", passOf(r, "E"));
    }

    /** 账面锁定值仍不等于在途合计时，L1 fail 而 E 仍 pass（证明失败确由 L1 引起），结论为 FAILED。 */
    @Test
    void ledgerFailsWhenLockStillDrifted() {
        Fake f = new Fake();
        f.stockLockValue = 7;
        f.stockInflightValue = 3;
        OpsRepairVerifier.Result r = runLedger(f);
        assertEquals("fail", passOf(r, "L1"));
        assertEquals("pass", passOf(r, "E"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /**
     * E 守护证据行：sku 98/102 的证据值 lock_stock=-24/-8 被洗成 0 或改成其他值时，
     * E fail 而 L1 仍 pass，结论为 FAILED。
     *
     * <p>E 必须独立于 L1 存在：L1 只比对被修复的那个 SKU，若 SQL 中 {@code id NOT IN (98,102)}
     * 的排除条件失效，L1 读不出任何异常，只能靠这一格单独拦下。
     */
    @Test
    void ledgerFailsWhenEvidenceRowWasTouched() {
        Fake a = new Fake();
        a.evidence98 = 0;
        OpsRepairVerifier.Result r = runLedger(a);
        assertEquals("pass", passOf(r, "L1"));
        assertEquals("fail", passOf(r, "E"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);

        Fake b = new Fake();
        b.evidence102 = -9;
        assertEquals("fail", passOf(runLedger(b), "E"));

        Fake c = new Fake();
        c.evidence102 = 8;
        assertEquals("fail", passOf(runLedger(c), "E"));
    }

    /** 被修复的 SKU 或证据行读不到时，结论为 INCONCLUSIVE，不得当作账面正常。 */
    @Test
    void ledgerInconclusiveWhenRowsUnreadable() {
        Fake a = new Fake();
        a.stockLockValue = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runLedger(a).conclusion);

        Fake b = new Fake();
        b.evidence98 = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runLedger(b).conclusion);
    }

    // ==================== 订单可见性恢复（restore_order_visibility）：判定项 V1/V2 ====================

    private OpsRepairVerifier.Result runVisibility(Fake f) {
        return new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_RESTORE_ORDER_VISIBILITY, 995801L, 7L, null);
    }

    /** 已恢复（delete_status=0）且 status 仍为进行中(1) 时，结论为 VERIFIED，读数恰好只有 V1/V2 两项。 */
    @Test
    void visibilityVerifiedWhenRestoredAndStatusUntouched() {
        OpsRepairVerifier.Result r = runVisibility(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("pass", passOf(r, "V2"));
        assertEquals(2, r.readings.size());
    }

    /** 恢复未生效（delete_status 仍为 1）时 V1 fail，结论为 FAILED。 */
    @Test
    void visibilityFailsWhenDeleteStatusNotRestored() {
        Fake f = new Fake();
        f.visibility = java.util.Map.of("delete_status", 1L, "status", 1L);
        OpsRepairVerifier.Result r = runVisibility(f);
        assertEquals("fail", passOf(r, "V1"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /** 本动作的核心纪律：status 被顺手改成 3 时 V2 fail，结论为 FAILED —— 恢复可见性不允许改动订单状态位。 */
    @Test
    void visibilityFailsWhenStatusWasTouched() {
        Fake f = new Fake();
        f.visibility = java.util.Map.of("delete_status", 0L, "status", 3L);
        OpsRepairVerifier.Result r = runVisibility(f);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("fail", passOf(r, "V2"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /** 订单行不存在（被物理删除）时，结论为 INCONCLUSIVE，不得当作已恢复。 */
    @Test
    void visibilityInconclusiveWhenRowMissing() {
        Fake f = new Fake();
        f.visibility = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runVisibility(f).conclusion);
    }

    // ==================== 处理退货申请（handle_return_apply）：判定项 V1/V2/V3 ====================

    private OpsRepairVerifier.Result runHandleReturn(Fake f) {
        return new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_HANDLE_RETURN_APPLY, 995901L, 7L, null);
    }

    /** status=1、handle_man=ops:7 且金额 10 ≤ pay 10 时，结论为 VERIFIED，读数恰好只有 V1/V2/V3 三项。 */
    @Test
    void handleReturnVerifiedWhenConfirmedByThisExecution() {
        OpsRepairVerifier.Result r = runHandleReturn(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("pass", passOf(r, "V2"));
        assertEquals("pass", passOf(r, "V3"));
        assertEquals(3, r.readings.size());
    }

    /** 确认退货未生效（申请单仍处于待处理状态 0）时 V1 fail，结论为 FAILED。 */
    @Test
    void handleReturnFailsWhenStatusNotConfirmed() {
        Fake f = new Fake();
        f.returnApply.put("status", 0L);
        OpsRepairVerifier.Result r = runHandleReturn(f);
        assertEquals("fail", passOf(r, "V1"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /** 本动作的核心纪律：handle_man 不是本次受控执行写入的标识（而是后台人工操作的痕迹）时 V2 fail，结论为 FAILED。 */
    @Test
    void handleReturnFailsWhenHandleManNotThisExecution() {
        Fake f = new Fake();
        f.returnApply.put("handle_man", "admin");
        OpsRepairVerifier.Result r = runHandleReturn(f);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("fail", passOf(r, "V2"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /** 金额独立复核：return_amount 超过 pay_amount 时 V3 fail，结论为 FAILED —— 即使执行器自身的金额校验失效，这里也必须拦住。 */
    @Test
    void handleReturnFailsWhenAmountExceedsPayable() {
        Fake f = new Fake();
        f.returnApply.put("return_amount", new java.math.BigDecimal("99.00"));
        OpsRepairVerifier.Result r = runHandleReturn(f);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("pass", passOf(r, "V2"));
        assertEquals("fail", passOf(r, "V3"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /** 行不存在 ⇒ INCONCLUSIVE。 */
    @Test
    void handleReturnInconclusiveWhenRowMissing() {
        Fake f = new Fake();
        f.returnApply = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runHandleReturn(f).conclusion);
    }

    // ==================== 退款状态对账（reconcile_refund_status）：判定项 V1/V2 ====================

    private OpsRepairVerifier.Result runRefundStatus(Fake f) {
        return new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_RECONCILE_REFUND_STATUS, 995901L, 7L, null);
    }

    /** 支付通道答 TRUE 并回填 refund_status=1、幂等号在位时，结论为 VERIFIED，读数恰好只有 V1/V2 两项。 */
    @Test
    void refundStatusVerifiedWhenConverged() {
        OpsRepairVerifier.Result r = runRefundStatus(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("pass", passOf(r, "V2"));
        assertEquals(2, r.readings.size());
    }

    /** 通道答 FALSE 并回填「明确失败」(2) 时，同样是收敛出的终态，结论为 VERIFIED（优于永远停留在 unknown）。 */
    @Test
    void refundStatusVerifiedWhenFailedConfirmed() {
        Fake f = new Fake();
        f.refundStatus.put("refund_status", 2L);
        OpsRepairVerifier.Result r = runRefundStatus(f);
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals("pass", passOf(r, "V1"));
    }

    /** 通道给不出明确答复、refund_status 仍为 0 时，结论为 INCONCLUSIVE（unknown 是合法终态，不能判成 FAILED）。 */
    @Test
    void refundStatusInconclusiveWhenStillUnknown() {
        Fake f = new Fake();
        f.refundStatus.put("refund_status", 0L);
        OpsRepairVerifier.Result r = runRefundStatus(f);
        assertEquals("fail", passOf(r, "V1"));
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, r.conclusion);
    }

    /** 行不存在 ⇒ INCONCLUSIVE。 */
    @Test
    void refundStatusInconclusiveWhenRowMissing() {
        Fake f = new Fake();
        f.refundStatus = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runRefundStatus(f).conclusion);
    }

    // ==================== 执行已批准退款（execute_approved_refund）：判定项 V1/V2 ====================

    private OpsRepairVerifier.Result runExecuteRefund(Fake f) {
        return new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_EXECUTE_APPROVED_REFUND, 995601L, 7L, null);
    }

    /** 退款成功（refund_status=1）且优惠券已回退（未还 0 枚）时，结论为 VERIFIED，读数恰好只有 V1/V2 两项。 */
    @Test
    void executeRefundVerifiedWhenSuccessAndCouponsReturned() {
        OpsRepairVerifier.Result r = runExecuteRefund(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("pass", passOf(r, "V2"));
        assertEquals(2, r.readings.size());
    }

    /** 通道明确答失败（refund_status=2）时 V1 fail，结论为 FAILED —— 退款成功只允许发生一次。 */
    @Test
    void executeRefundFailsWhenChannelExplicitlyFailed() {
        Fake a = new Fake();
        a.refundExec.put("refund_status", 2L);
        OpsRepairVerifier.Result r = runExecuteRefund(a);
        assertEquals("fail", passOf(r, "V1"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /**
     * refund_status=0（unknown / 尚未落账）时，结论必须是 INCONCLUSIVE 而不是 FAILED。
     *
     * <p>退款执行可能已提交而响应丢失（网关把订单转入 RECOVERING 后会再来确认），此刻读到的 0
     * 只说明「还没看到结果」，不是「退款失败」。判成 FAILED 会把"钱可能已退"写成"未生效"。
     * 与退款状态对账分支 {@code verifyRefundStatus} 对同一状态的处理保持一致。
     */
    @Test
    void executeRefundInconclusiveWhenRefundStatusUnknown() {
        Fake b = new Fake();
        b.refundExec.put("refund_status", 0L);
        OpsRepairVerifier.Result r = runExecuteRefund(b);
        assertEquals("fail", passOf(r, "V1"));
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, r.conclusion);
    }

    /** 退款成功但优惠券未回退（仍挂着 1 枚）时 V2 fail，结论为 FAILED —— "钱退了券没退"不允许被验证放行。 */
    @Test
    void executeRefundFailsWhenCouponNotReturned() {
        Fake f = new Fake();
        f.unreturnedCoupons = 1L;
        OpsRepairVerifier.Result r = runExecuteRefund(f);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("fail", passOf(r, "V2"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /** 行不存在 ⇒ INCONCLUSIVE。 */
    @Test
    void executeRefundInconclusiveWhenRowMissing() {
        Fake f = new Fake();
        f.refundExec = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runExecuteRefund(f).conclusion);
    }
}
