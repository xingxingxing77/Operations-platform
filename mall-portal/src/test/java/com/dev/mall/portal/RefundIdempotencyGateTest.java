package com.dev.mall.portal;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.portal.dao.PortalPaymentDao;
import com.dev.mall.portal.domain.RefundContext;
import com.dev.mall.portal.service.impl.AlipayRefundServiceImpl;
import com.dev.mall.portal.service.refund.RefundChannel;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 幂等键竞态的判据（缺陷 T-47：{@code bindRefundTrade} 的返回值原来没被判断）。
 *
 * <p>条件更新 {@code WHERE id = ? AND refund_trade_no IS NULL} 保证"只有一个线程赢"，
 * 但赢没赢要看**受影响行数**。原来代码不看返回值就继续往下走 ⇒ 并发下 N 个线程都会去调通道，
 * 防重复退款只剩支付宝侧按 {@code out_request_no} 去重兜底。
 *
 * <p>两条用例互为对照：桩返回 0 行（抢输）必须被挡且**不许走到通道**；
 * 桩返回 1 行（抢赢）必须走到通道 —— 批14 抽接缝之后，"到没到通道"直接读 {@link CountingChannel#refundCalls}
 * （改前是靠"没注入 alipayClient 所以 NPE"间接推定的）。
 */
class RefundIdempotencyGateTest {

    private static final class StubDao implements PortalPaymentDao {
        private final int bindRows;
        private final RefundContext after;
        private boolean bound;
        private int channelFailures;
        private Integer lastRefundStatus;

        StubDao(int bindRows, RefundContext after) {
            this.bindRows = bindRows;
            this.after = after;
        }

        @Override
        public int markPaidByOrderSn(String orderSn, Integer payType) {
            return 0;
        }

        @Override
        public int markPaidById(Long orderId, Integer payType) {
            return 0;
        }

        @Override
        public int bindRefundTrade(Long applyId, String refundTradeNo, BigDecimal refundAmount) {
            bound = true;
            return bindRows;
        }

        /** 直接进入「号已在库里」的状态：模拟上一次请求崩在写回终态之前 */
        void boundAlready() {
            bound = true;
        }

        /** 只有真走到通道并失败时才会被调 ⇒ 它就是"到没到通道 + 落成什么状态"的读数 */
        @Override
        public int updateRefundStatus(Long applyId, Integer refundStatus) {
            channelFailures++;
            lastRefundStatus = refundStatus;
            return 1;
        }

        /** 第一次读：还没落号；之后读到的是"别人已经落好号"的样子 */
        @Override
        public RefundContext selectRefundContext(Long applyId) {
            return bound ? after : notBound();
        }

        /**
         * D95 新增的成功态条件写。⚠️ 本类的两个读数（{@code channelFailures} / {@code lastRefundStatus}）只跟
         * **失败那一支**（"到没到通道 + 落成什么状态"）⇒ 这里⛔ 不动它们，否则会把成功路径混进失败账。
         */
        @Override
        public int markRefundSuccessOnce(Long applyId) {
            return 1;
        }

        private RefundContext notBound() {
            RefundContext c = new RefundContext();
            c.setApplyId(11L);
            c.setApplyStatus(2);            // 已完成（T-45 之后这是退款前置）
            c.setRefundStatus(null);
            c.setRefundTradeNo(null);
            c.setReturnAmount(new BigDecimal("591.05"));
            c.setOrderPayAmount(new BigDecimal("600.00"));
            // T-48① 的单号门在状态门之后：本类测的是幂等/竞态，不是单号门，
            // 所以夹具必须带上单号，否则 4 条会被单号门一起打死、测错东西（单号门自己的判据在 RefundStatusGateTest）
            c.setCompanyNo("SF11-0001");
            return c;
        }
    }

    /**
     * 通道桩：一旦被调就抛（= 结果未知，等价于真通道那边「占位密钥抛 InvalidKeyException」那一档）。
     * 🔴 计数就是证据，不用异常类型当判据（历史上 catch(Exception) 把 NPE 吞掉过，见注释）。
     */
    private static final class CountingChannel implements RefundChannel {
        private int refundCalls;
        private int queryCalls;

        @Override
        public String name() {
            return "counting";
        }

        @Override
        public void ensureUsable() {
            // 通道可用，让流程往下走
        }

        @Override
        public boolean refund(RefundContext context) {
            refundCalls++;
            throw new IllegalStateException("通道桩：模拟调用异常（结果未知）");
        }

        @Override
        public Boolean queryRefunded(RefundContext context) {
            queryCalls++;
            return null;
        }
    }

    private static AlipayRefundServiceImpl service(PortalPaymentDao dao, RefundChannel channel) {
        AlipayRefundServiceImpl svc = new AlipayRefundServiceImpl();
        ReflectionTestUtils.setField(svc, "paymentDao", dao);
        ReflectionTestUtils.setField(svc, "refundChannel", channel);
        return svc;
    }

    private static RefundContext boundByOther(int refundStatus) {
        RefundContext c = new RefundContext();
        c.setApplyId(11L);
        c.setApplyStatus(2);
        c.setRefundStatus(refundStatus);
        c.setRefundTradeNo("RF11-1");
        c.setReturnAmount(new BigDecimal("591.05"));
        c.setRefundAmount(new BigDecimal("591.05"));
        c.setOrderPayAmount(new BigDecimal("600.00"));
        c.setCompanyNo("SF11-0001");   // T-48①：同 notBound()，本类不测单号门
        return c;
    }

    @Test
    void losingTheBindRaceMustNotReachTheChannel() {
        // 抢输：条件更新 0 行、赢家状态还是「已发起(0)」⇒ 必须拒，且**一次都不许走到通道**
        StubDao dao = new StubDao(0, boundByOther(0));
        CountingChannel channel = new CountingChannel();

        ApiException e = assertThrows(ApiException.class, () -> service(dao, channel).refund(11L, "test"));
        assertTrue(e.getMessage().contains("重复提交"), e.getMessage());
        assertEquals(0, channel.refundCalls, "抢输的一方不得调通道（T-47 的全部要点）");
        assertEquals(0, channel.queryCalls, "抢输的一方也不得去查单（号不是它的）");
        assertEquals(0, dao.channelFailures, "抢输的一方不得写任何退款状态");
    }

    @Test
    void losingTheRaceButWinnerAlreadyRefundedReturnsContext() {
        // 抢输但赢家已退成功(1) ⇒ 走幂等短路，返回上下文而不是再退一次
        RefundContext done = boundByOther(1);
        StubDao dao = new StubDao(0, done);
        CountingChannel channel = new CountingChannel();

        RefundContext result = service(dao, channel).refund(11L, "test");
        assertEquals("RF11-1", result.getRefundTradeNo());
        assertEquals(0, channel.refundCalls, "赢家已退成功 ⇒ 走幂等短路，不得重复调通道");
        assertEquals(0, dao.channelFailures, "短路一支都不许写库（把 1 改回 2 就是资损方向的账面破坏）");
    }

    @Test
    void winningTheBindRaceDoesReachTheChannel() {
        // 阳性对照：抢赢（1 行）必须继续走到通道。通道桩一被调就抛 ⇒
        // 服务按「结果未知」标成 2-失败、幂等号不换（重发仍是同一笔 out_request_no）
        StubDao dao = new StubDao(1, boundByOther(0));
        CountingChannel channel = new CountingChannel();

        service(dao, channel).refund(11L, "test");
        assertEquals(1, channel.refundCalls, "抢赢的一方必须走到通道");
        assertEquals(1, dao.channelFailures, "通道异常必须落一次状态");
        assertEquals(2, dao.lastRefundStatus, "通道异常应标成 2-失败，且幂等号不换");
    }

    @Test
    void unknownResultIsAskedByQueryBeforeBeingResent() {
        // 批14 查单兜底：号已落、状态还是 0（崩在「已发出、未写回」窗口）⇒ 先问通道一句，再决定重发
        StubDao dao = new StubDao(1, boundByOther(0));
        dao.boundAlready();                     // 走「号已在库里」那一支，不进 bindRefundTrade
        CountingChannel channel = new CountingChannel();

        service(dao, channel).refund(11L, "test");
        assertEquals(1, channel.queryCalls, "结果未知必须先查单，不能直接重发");
        assertEquals(1, channel.refundCalls, "通道回答「说不清」(null) ⇒ 按原幂等号重发一次");
        assertEquals(2, dao.lastRefundStatus, "重发仍失败 ⇒ 落 2，号不换");
    }
}
