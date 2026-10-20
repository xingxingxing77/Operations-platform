package com.dev.mall.ops;

import com.dev.mall.component.OpsRepairVerifier;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.sql.Timestamp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M7a 判据：{@link OpsRepairVerifier} 的有效判定集 V1/V2/V4/V5/V6 逐条（02 §4.1）。
 *
 * <p>用注入的假读数件（&#x26D4; 不起库、&#x26D4; 不跨服务）——判定逻辑与「从哪读」解耦；
 * 每格只改一个读数来源，断言「该格 fail 恰红、其余格不动」，防一条断言把整条链变恒真。
 */
class OpsRepairVerifierTest {

    /** 可单格注入的假读数件：默认全通过，逐格改一个字段造负向。 */
    static class Fake implements OpsRepairVerifier.Readings {
        Long status = 1L;
        Timestamp paymentTime = new Timestamp(System.currentTimeMillis());
        Integer payType = 1;
        long activeRefunds = 0L;
        long receipts = 1L;
        long audits = 1L;
        long unreturnedCoupons = 0L;
        boolean throwOnOrder = false;
        /** 秒杀判定集（S1/V6）默认全通过；逐格改一个造负向。 */
        Integer seckillRedis = 93;
        Integer seckillDb = 93;
        long seckillAudits = 1L;
        /** ES 失败账重放判定集（E1/E2/V6）默认全通过。 */
        long esSyncPending = 0L;
        /** R3（B-06）：最后一次 E1 读数拿到的 executionId（证明窗口是按本次执行取的，不是全局口径）。 */
        long lastEsPendingExecutionId = -1L;
        java.util.List<Long> esResolved = java.util.List.of();
        java.util.Set<Long> esExisting = java.util.Set.of();
        /** 超时关单扫描判定集（W1/V6）默认全通过：执行行 create_time + 窗宽都有，残余 0。 */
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

        // ---- C-1（reconcile_stock_lock_ledger，MO-M11-6b）的三枚读数 ----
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

        /** R3（B-07）：该单的商品 SKU 清单（默认空 = 不涉 C-3 判定集）。 */
        java.util.List<Long> orderSkus = java.util.List.of();

        @Override
        public java.util.List<Long> orderItemSkus(long orderId) {
            return orderSkus;
        }

        @Override
        public java.util.Map<String, Object> orderReceiveState(long orderId) {
            return null;   // 本件判据不涉 A-4 判定集；满足接口形状即可
        }

        // ---- D-4（reconcile_coupon_quota）读数：默认全通过（count+receive == 总量、history 对齐） ----
        java.util.Map<String, Object> couponQuota = java.util.Map.of(
                "count", 9L, "receive_count", 1L, "history_rows", 1L);

        @Override
        public java.util.Map<String, Object> couponQuotaState(long couponId) {
            return couponQuota;
        }

        // ---- A-5（restore_order_visibility）读数：默认已恢复（delete_status=0 且 status=1 进行中） ----
        java.util.Map<String, Object> visibility =
                java.util.Map.of("delete_status", 0L, "status", 1L);

        @Override
        public java.util.Map<String, Object> orderVisibilityState(long orderId) {
            return visibility;
        }

        // ---- D-1（handle_return_apply）读数：默认全通过（status=1、handle_man=ops:7、金额 10 ≤ pay 10） ----
        java.util.Map<String, Object> returnApply = new java.util.LinkedHashMap<>(java.util.Map.of(
                "status", 1L, "handle_man", "ops:7",
                "return_amount", new java.math.BigDecimal("10.00"),
                "pay_amount", new java.math.BigDecimal("10.00")));

        @Override
        public java.util.Map<String, Object> returnApplyState(long applyId) {
            return returnApply;
        }

        // ---- B-4（reconcile_refund_status）读数：默认已收敛（refund_status=1 成功 + 幂等号在位） ----
        java.util.Map<String, Object> refundStatus = new java.util.LinkedHashMap<>(java.util.Map.of(
                "refund_status", 1L, "refund_trade_no", "RF995901-1"));

        @Override
        public java.util.Map<String, Object> refundStatusState(long applyId) {
            return refundStatus;
        }

        // ---- B-3（execute_approved_refund）读数：默认成功（refund_status=1）且券已回退（order 995601 无未还券） ----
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

    /** 阳性对照：全通过 ⇒ VERIFIED，且五格都在。 */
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
     * 🔴 R3（B-05）：V6 只作读数留痕，**不参与判定**。
     *
     * <p>原用例 `v6FailsWhenAuditMissing` 断言"审计缺失 ⇒ FAILED"，但它测的是恒真路径：
     * 受理审计 `exec:{id}:attempt:0` 由网关在验证前必写，`audits=0` 在真链上不可能出现
     * （= 判据在钉一个不会发生的分支）。现在钉反过来：即使读数造出 0，结论也必须由业务读数决定。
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

    // ---------------- R3：B-06 / B-07 ----------------

    /** 🔴 R3（B-06）：E1 的 PENDING 读数必须按**本次执行**取（原实现是全局 COUNT(*)，与执行无关）。 */
    @Test
    void esPendingIsScopedToThisExecution() {
        Fake f = new Fake();
        new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_REPLAY_ES_SYNC_FAILURE, -1L, 42L, "1:replay_es_sync_failure:1");
        assertEquals(42L, f.lastEsPendingExecutionId,
                "E1 的读数口必须收到本次 executionId（全局口径会把执行之后新欠的行也算进来）");
    }

    /**
     * 🔴 R3（B-06）的接线闸：读数口签名的参数必须**真被 SQL 用上**。
     * 只看"调用时传了 id"不够（实现可以收下就丢），⛔ 那是判据恒真；这里钉 SQL 里必须有执行行子查询。
     */
    @Test
    void esPendingQueryUsesTheExecutionWindow() throws Exception {
        // cwd = mall-admin 模块目录（单模块跑）或仓库根（reactor 跑）⇒ 两个候选都试，⛔ 找不到就明说
        java.nio.file.Path target = null;
        for (java.nio.file.Path candidate : java.util.List.of(
                java.nio.file.Path.of("src/main/java/com/dev/mall/component/OpsRepairVerifier.java"),
                java.nio.file.Path.of("mall-admin/src/main/java/com/dev/mall/component/OpsRepairVerifier.java"))) {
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
     * 🔴 R3（B-07）：订单只含证据 SKU（98/102）时，L1 循环一次都没比 —— 原实现 `true && 空` 念成通过。
     * 现在必须 INCONCLUSIVE（"这单没有可判对象" ≠ "账实相符"）。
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

    /** 阳性对照：同一判定集在"有可判 SKU 且账实相符"时仍是 VERIFIED（否则上面那条只是恒红）。 */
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

    // ---------------- 卡 M11 第五件：超时关单扫描判定集 W1/V6 ----------------

    private OpsRepairVerifier.Result runSweep(Fake f) {
        return new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_RUN_TIMEOUT_CANCEL_SWEEP, -1L, 7L, "1:run_timeout_cancel_sweep:1");
    }

    /** 阳性对照：窗口内残余 0 ⇒ W1/V6 两格都 pass ⇒ VERIFIED。 */
    @Test
    void sweepVerifiedWhenNothingOverdueRemains() {
        OpsRepairVerifier.Result r = runSweep(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals(2, r.readings.size());
        assertEquals("pass", passOf(r, "W1"));
        assertEquals("pass", passOf(r, "V6"));
    }

    /** W1 单独承重：残余 &gt; 0 ⇒ W1 fail（V6 仍 pass，证明不是审计格承的重）⇒ FAILED。 */
    @Test
    void sweepFailsWhenOverdueRemains() {
        Fake f = new Fake();
        f.overdueUnclosed = 2L;
        OpsRepairVerifier.Result r = runSweep(f);
        assertEquals("fail", passOf(r, "W1"));
        assertEquals("pass", passOf(r, "V6"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /** 缺界（执行行读不到 create_time）/ 缺窗宽 ⇒ 不可确认（&#x26D4; 不当作通过）。 */
    @Test
    void sweepInconclusiveWhenBoundaryUnreadable() {
        Fake f = new Fake();
        f.executionCreateTime = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runSweep(f).conclusion);

        Fake g = new Fake();
        g.normalOrderOvertime = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runSweep(g).conclusion);
    }

    // ================= C-1 `reconcile_stock_lock_ledger`：判定集 L1/E（MO-M11-6b / D104-1）

    private OpsRepairVerifier.Result runLedger(Fake f) {
        return new OpsRepairVerifier(f).verifyForAction(OpsRepairVerifier.ACTION_RECONCILE_STOCK_LOCK_LEDGER,
                110L, 9L, "9:reconcile_stock_lock_ledger:1");
    }

    /** 阳性对照：两格都过 ⇒ VERIFIED，且判定集**恰为** L1/E（⛔ 别把别的动作的格子混进来冒充覆盖）。 */
    @Test
    void ledgerVerifiedWhenLockEqualsInflightAndEvidenceIntact() {
        OpsRepairVerifier.Result r = runLedger(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals(2, r.readings.size());
        assertEquals("pass", passOf(r, "L1"));
        assertEquals("pass", passOf(r, "E"));
    }

    /** L1 单独承重：账面仍不等于 Σ在途 ⇒ L1 fail 而 E 仍 pass ⇒ FAILED（隔壁绿证明红的是这一格）。 */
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
     * E 单独承重：证据行被洗成 0 / 被改成别的负数 ⇒ E fail 而 L1 仍 pass ⇒ FAILED。
     * 🔴 这一格的存在理由：L1 只看被修的那个 SKU，「摘掉 SQL 里那句 id NOT IN (98,102)」这种失效
     * 在 L1 上完全读不出来（AGENTS.md §2 的守门员必须是独立的一格）。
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

    /** 读不到行（被修的 SKU 不在库里 / 证据行不在库里）⇒ INCONCLUSIVE，⛔ 不能当「账面没问题」。 */
    @Test
    void ledgerInconclusiveWhenRowsUnreadable() {
        Fake a = new Fake();
        a.stockLockValue = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runLedger(a).conclusion);

        Fake b = new Fake();
        b.evidence98 = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runLedger(b).conclusion);
    }

    // ==================== A-5（restore_order_visibility）判定集 V1/V2 ====================

    private OpsRepairVerifier.Result runVisibility(Fake f) {
        return new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_RESTORE_ORDER_VISIBILITY, 995801L, 7L, null);
    }

    /** 阳性对照：delete_status=0 且 status 仍进行中(1) ⇒ VERIFIED，且恰好 V1/V2 两格。 */
    @Test
    void visibilityVerifiedWhenRestoredAndStatusUntouched() {
        OpsRepairVerifier.Result r = runVisibility(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("pass", passOf(r, "V2"));
        assertEquals(2, r.readings.size());
    }

    /** V1 承重：delete_status 还是 1（恢复没生效）⇒ FAILED。 */
    @Test
    void visibilityFailsWhenDeleteStatusNotRestored() {
        Fake f = new Fake();
        f.visibility = java.util.Map.of("delete_status", 1L, "status", 1L);
        OpsRepairVerifier.Result r = runVisibility(f);
        assertEquals("fail", passOf(r, "V1"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /** V2 承重（本动作核心纪律）：status 被顺手动到 3 ⇒ FAILED —— "只回滚可见性"不许碰状态位。 */
    @Test
    void visibilityFailsWhenStatusWasTouched() {
        Fake f = new Fake();
        f.visibility = java.util.Map.of("delete_status", 0L, "status", 3L);
        OpsRepairVerifier.Result r = runVisibility(f);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("fail", passOf(r, "V2"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /** 行不存在（订单被物理删了）⇒ INCONCLUSIVE，⛔ 不当「已恢复」。 */
    @Test
    void visibilityInconclusiveWhenRowMissing() {
        Fake f = new Fake();
        f.visibility = null;
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, runVisibility(f).conclusion);
    }

    // ==================== D-1（handle_return_apply）判定集 V1/V2/V3 ====================

    private OpsRepairVerifier.Result runHandleReturn(Fake f) {
        return new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_HANDLE_RETURN_APPLY, 995901L, 7L, null);
    }

    /** 阳性对照：status=1 + handle_man=ops:7 + 金额 10 ≤ pay 10 ⇒ VERIFIED，恰好 V1/V2/V3 三格。 */
    @Test
    void handleReturnVerifiedWhenConfirmedByThisExecution() {
        OpsRepairVerifier.Result r = runHandleReturn(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("pass", passOf(r, "V2"));
        assertEquals("pass", passOf(r, "V3"));
        assertEquals(3, r.readings.size());
    }

    /** V1 承重：申请单还在待处理（0）——确认退货没生效 ⇒ FAILED。 */
    @Test
    void handleReturnFailsWhenStatusNotConfirmed() {
        Fake f = new Fake();
        f.returnApply.put("status", 0L);
        OpsRepairVerifier.Result r = runHandleReturn(f);
        assertEquals("fail", passOf(r, "V1"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /** V2 承重（本动作核心纪律）：handle_man 不是本次受控执行写的标识（后台人工口写的）⇒ FAILED。 */
    @Test
    void handleReturnFailsWhenHandleManNotThisExecution() {
        Fake f = new Fake();
        f.returnApply.put("handle_man", "admin");
        OpsRepairVerifier.Result r = runHandleReturn(f);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("fail", passOf(r, "V2"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /** V3 承重（金额门独立复核）：return_amount 超 pay_amount ⇒ FAILED —— 执行器那道门失效时这里必须顶住。 */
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

    // ==================== B-4（reconcile_refund_status）判定集 V1/V2 ====================

    private OpsRepairVerifier.Result runRefundStatus(Fake f) {
        return new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_RECONCILE_REFUND_STATUS, 995901L, 7L, null);
    }

    /** 阳性对照：通道答 TRUE 回填成功（refund_status=1）+ 幂等号在位 ⇒ VERIFIED，恰好 V1/V2 两格。 */
    @Test
    void refundStatusVerifiedWhenConverged() {
        OpsRepairVerifier.Result r = runRefundStatus(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("pass", passOf(r, "V2"));
        assertEquals(2, r.readings.size());
    }

    /** 通道答 FALSE 回填「明确失败」(2) —— 也是收敛出的终态 ⇒ VERIFIED（比永远 unknown 好）。 */
    @Test
    void refundStatusVerifiedWhenFailedConfirmed() {
        Fake f = new Fake();
        f.refundStatus.put("refund_status", 2L);
        OpsRepairVerifier.Result r = runRefundStatus(f);
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals("pass", passOf(r, "V1"));
    }

    /** 承重格：通道说不清 ⇒ refund_status 仍是 0 ⇒ INCONCLUSIVE（unknown 是合法终态，⛔ 不落 FAILED）。 */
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

    // ==================== B-3（execute_approved_refund）判定集 V1/V2 ====================

    private OpsRepairVerifier.Result runExecuteRefund(Fake f) {
        return new OpsRepairVerifier(f).verifyForAction(
                OpsRepairVerifier.ACTION_EXECUTE_APPROVED_REFUND, 995601L, 7L, null);
    }

    /** 阳性对照：refund_status=1 + 券已回退（0 未还）⇒ VERIFIED，恰好 V1/V2 两格。 */
    @Test
    void executeRefundVerifiedWhenSuccessAndCouponsReturned() {
        OpsRepairVerifier.Result r = runExecuteRefund(new Fake());
        assertEquals(OpsRepairVerifier.VERIFIED, r.conclusion);
        assertEquals("pass", passOf(r, "V1"));
        assertEquals("pass", passOf(r, "V2"));
        assertEquals(2, r.readings.size());
    }

    /** V1 承重：通道明确失败（2）⇒ FAILED —— 成功只许一次。 */
    @Test
    void executeRefundFailsWhenChannelExplicitlyFailed() {
        Fake a = new Fake();
        a.refundExec.put("refund_status", 2L);
        OpsRepairVerifier.Result r = runExecuteRefund(a);
        assertEquals("fail", passOf(r, "V1"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    /**
     * 🔴 R0-B01：`refund_status=0`（unknown / 尚未落账）⇒ **INCONCLUSIVE**，⛔ 不是 FAILED。
     *
     * <p>理由：执行口可能已提交而响应丢失（网关转 RECOVERING 后会再来），此刻读到的 0 只说明
     * 「还没看到结果」，不是「退款失败」。把它判 FAILED 会把"钱可能已退"写成"未生效"。
     * 与 `reconcile_refund_status` 的同口径分支（`verifyRefundStatus`）逐字一致。
     */
    @Test
    void executeRefundInconclusiveWhenRefundStatusUnknown() {
        Fake b = new Fake();
        b.refundExec.put("refund_status", 0L);
        OpsRepairVerifier.Result r = runExecuteRefund(b);
        assertEquals("fail", passOf(r, "V1"));
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, r.conclusion);
    }

    /** V2 承重：退款成功但券还挂着（未回退 1 枚）⇒ FAILED —— "钱退了券没退"不许被验证器放行。 */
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
