package com.dev.mall.portal;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.portal.dao.PortalPaymentDao;
import com.dev.mall.portal.domain.RefundContext;
import com.dev.mall.portal.service.impl.AlipayRefundServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 退款**状态门**的判据（缺陷来源 T-45）。
 *
 * <p>建表注释 {@code document/sql/mall.sql:760} 是权威口径：
 * {@code status} 0-&gt;待处理；1-&gt;退货中；2-&gt;已完成；3-&gt;已拒绝。
 * 原实现把"已完成"写成 1，等于货还没收到就能把钱退出去 —— 常量名和注释跟着一起标错。
 * 这组用例就是把"必须是 2"钉死，防止再被改回去。
 *
 * <p>不需要任何中间件：DAO 用手写桩，{@code alipayClient} 故意不注入 ——
 * <strong>真去调通道会 NPE，所以"没 NPE"本身就是"没走到通道"的证据</strong>。
 */
class RefundStatusGateTest {

    /** 只返回预设上下文、并记录有没有被写库的桩 */
    private static final class StubDao implements PortalPaymentDao {
        private final RefundContext context;
        private int bindings;
        private int statusUpdates;

        StubDao(RefundContext context) {
            this.context = context;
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
            bindings++;
            return 1;
        }

        @Override
        public int updateRefundStatus(Long applyId, Integer refundStatus) {
            statusUpdates++;
            return 1;
        }

        @Override
        public RefundContext selectRefundContext(Long applyId) {
            return context;
        }
    }

    private static AlipayRefundServiceImpl service(PortalPaymentDao dao, boolean refundEnabled) {
        AlipayRefundServiceImpl svc = new AlipayRefundServiceImpl();
        ReflectionTestUtils.setField(svc, "paymentDao", dao);
        ReflectionTestUtils.setField(svc, "refundEnabled", refundEnabled);
        return svc;
    }

    private static RefundContext ctx(int applyStatus, Integer refundStatus) {
        RefundContext c = new RefundContext();
        c.setApplyId(4L);
        c.setApplyStatus(applyStatus);
        c.setRefundStatus(refundStatus);
        c.setReturnAmount(new BigDecimal("10.00"));
        c.setOrderPayAmount(new BigDecimal("20.00"));
        return c;
    }

    @Test
    void status1IsRefundInProgressNotFinished() {
        // 1 = 退货中（货还没收到）⇒ 必须挡，且挡在落幂等键之前
        StubDao dao = new StubDao(ctx(1, null));
        AlipayRefundServiceImpl svc = service(dao, true);

        ApiException e = assertThrows(ApiException.class, () -> svc.refund(4L, "test"));
        assertTrue(e.getMessage().contains("尚未处理完成"), e.getMessage());
        assertEquals(0, dao.bindings, "被状态门挡住时不该已经落退款单号");
    }

    @Test
    void status2PassesTheGate() {
        // 阳性对照：已完成(2) 的申请能通过状态门。
        // 这里让它再命中"已退成功"的短路，直接返回上下文 —— 既证明门过了，又不会去碰通道
        RefundContext finished = ctx(2, 1);
        StubDao dao = new StubDao(finished);
        AlipayRefundServiceImpl svc = service(dao, true);

        assertSame(finished, svc.refund(4L, "test"));
        assertEquals(0, dao.bindings, "短路返回时不该重新落号");
    }

    @Test
    void switchIsCheckedBeforeStatus() {
        // 顺序不能反：通道没开时先报"通道未开启"，否则会把环境问题说成业务问题
        ApiException e = assertThrows(ApiException.class,
                () -> service(new StubDao(ctx(1, null)), false).refund(4L, "test"));
        assertTrue(e.getMessage().contains("alipay.refund.enabled"), e.getMessage());
    }
}
