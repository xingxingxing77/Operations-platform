package com.dev.mall.portal;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.portal.dao.PortalPaymentDao;
import com.dev.mall.portal.domain.RefundContext;
import com.dev.mall.portal.service.impl.AlipayRefundServiceImpl;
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
 * 桩返回 1 行（抢赢）必须走到通道 —— 这里用"没注入 alipayClient 所以会 NPE"来证明真走到了，
 * 否则"没调通道"和"根本没执行到那一步"就分不清了。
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

        /** 只有真走到通道并失败时才会被调（invokeAlipay 的 catch 分支）⇒ 它就是"到没到通道"的读数 */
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

        private RefundContext notBound() {
            RefundContext c = new RefundContext();
            c.setApplyId(11L);
            c.setApplyStatus(2);            // 已完成（T-45 之后这是退款前置）
            c.setRefundStatus(null);
            c.setRefundTradeNo(null);
            c.setReturnAmount(new BigDecimal("591.05"));
            c.setOrderPayAmount(new BigDecimal("600.00"));
            return c;
        }
    }

    private static AlipayRefundServiceImpl service(PortalPaymentDao dao) {
        AlipayRefundServiceImpl svc = new AlipayRefundServiceImpl();
        ReflectionTestUtils.setField(svc, "paymentDao", dao);
        ReflectionTestUtils.setField(svc, "refundEnabled", true);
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
        return c;
    }

    @Test
    void losingTheBindRaceMustNotReachTheChannel() {
        // 抢输：条件更新 0 行、赢家状态还是「已发起(0)」⇒ 必须拒，且**一次都不许走到通道**
        StubDao dao = new StubDao(0, boundByOther(0));
        ApiException e = assertThrows(ApiException.class, () -> service(dao).refund(11L, "test"));
        assertTrue(e.getMessage().contains("重复提交"), e.getMessage());
        assertEquals(0, dao.channelFailures, "抢输的一方不得调通道（T-47 的全部要点）");
    }

    @Test
    void losingTheRaceButWinnerAlreadyRefundedReturnsContext() {
        // 抢输但赢家已退成功(1) ⇒ 走幂等短路，返回上下文而不是再退一次
        RefundContext done = boundByOther(1);
        StubDao dao = new StubDao(0, done);
        RefundContext result = service(dao).refund(11L, "test");
        assertEquals("RF11-1", result.getRefundTradeNo());
        assertEquals(0, dao.channelFailures, "赢家已退成功 ⇒ 走幂等短路，不得重复调通道");
    }

    @Test
    void winningTheBindRaceDoesReachTheChannel() {
        // 阳性对照：抢赢（1 行）必须继续走到通道。alipayClient 故意没注入 ⇒ 走到 :108 就抛，
        // 而 invokeAlipay 的 catch 会把它标成"退款失败(2)"落库 —— 所以 statusUpdates/lastRefundStatus
        // 就是"到没到通道"的可见证据。没有这条，上面两条"没调通道"可能只是根本没执行到那里。
        // ⚠️ 别用 assertThrows(NPE) 当判据：catch(Exception) 会把 NPE 吞掉（本轮就是这么踩的）。
        StubDao dao = new StubDao(1, boundByOther(0));
        service(dao).refund(11L, "test");
        assertEquals(1, dao.channelFailures, "抢赢的一方必须走到通道（并被标记失败）");
        assertEquals(2, dao.lastRefundStatus, "通道异常应标成 2-失败，且幂等号不换");
    }
}
