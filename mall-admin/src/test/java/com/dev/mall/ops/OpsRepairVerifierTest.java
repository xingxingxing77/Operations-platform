package com.dev.mall.ops;

import com.dev.mall.component.OpsRepairVerifier;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.sql.Timestamp;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
        public long esSyncPendingCount() {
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

    @Test
    void v6FailsWhenAuditMissing() {
        Fake f = new Fake();
        f.audits = 0L;
        OpsRepairVerifier.Result r = run(f);
        assertEquals("fail", passOf(r, "V6"));
        assertEquals(OpsRepairVerifier.FAILED, r.conclusion);
    }

    @Test
    void sqlExceptionInconclusive() {
        Fake f = new Fake();
        f.throwOnOrder = true;
        OpsRepairVerifier.Result r = run(f);
        assertEquals(OpsRepairVerifier.INCONCLUSIVE, r.conclusion);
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
}
