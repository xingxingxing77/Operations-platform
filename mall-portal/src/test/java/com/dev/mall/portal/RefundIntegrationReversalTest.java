package com.dev.mall.portal;

import com.dev.mall.portal.dao.PortalCouponDao;
import com.dev.mall.portal.dao.PortalPaymentDao;
import com.dev.mall.portal.domain.RefundContext;
import com.dev.mall.portal.service.UmsMemberService;
import com.dev.mall.portal.service.impl.AlipayRefundServiceImpl;
import com.dev.mall.portal.service.refund.RefundChannel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * D95 第二半 · **退款成功时的同笔冲销**（2026-10-11 · A 档零服务 · 全 Mockito）。
 *
 * <p>治的缺口：退款链路上**从来没有**积分/成长值冲销（全仓 `grep 冲销` 零命中）⇒ 钱退了、当初挣的分还在。
 * 本批把冲销挂在 {@code markRefunded} 里，并把它**只跑一次**这件事钉在 `markRefundSuccessOnce` 这道 CAS 上。
 *
 * <p>三条判据对应 D95 的三处待拍口径：① **冲销一次**（整单退逐值 / 部分退按比例）；
 * ② **重复回调不冲两次**（CAS 抢输 ⇒ 一次都不冲）；③ **冲销失败不阻断退款**。
 */
class RefundIntegrationReversalTest {

    private PortalPaymentDao dao;
    private RefundChannel channel;
    private PortalCouponDao couponDao;
    private UmsMemberService memberService;
    private AlipayRefundServiceImpl svc;

    @BeforeEach
    void setUp() {
        dao = mock(PortalPaymentDao.class);
        channel = mock(RefundChannel.class);
        couponDao = mock(PortalCouponDao.class);
        memberService = mock(UmsMemberService.class);
        svc = new AlipayRefundServiceImpl();
        ReflectionTestUtils.setField(svc, "paymentDao", dao);
        ReflectionTestUtils.setField(svc, "refundChannel", channel);
        ReflectionTestUtils.setField(svc, "portalCouponDao", couponDao);
        ReflectionTestUtils.setField(svc, "umsMemberService", memberService);
        // 一条能走到"退款成功"的最小装配：抢到号 + 通道说成功 + CAS 抢赢
        when(dao.bindRefundTrade(anyLong(), anyString(), any())).thenReturn(1);
        when(dao.markRefundSuccessOnce(anyLong())).thenReturn(1);
        when(channel.refund(any(RefundContext.class))).thenReturn(true);
        when(couponDao.returnUsedCouponByOrder(anyLong())).thenReturn(0);
    }

    private static RefundContext ctx(String returnAmount, String payAmount,
                                     int integration, int growth, Long memberId) {
        RefundContext c = new RefundContext();
        c.setApplyId(4L);
        c.setOrderId(9L);
        c.setApplyStatus(2);
        c.setRefundStatus(0);
        c.setCompanyNo("SF1234567890");
        c.setReturnAmount(new BigDecimal(returnAmount));
        c.setOrderPayAmount(new BigDecimal(payAmount));
        c.setOrderIntegration(integration);
        c.setOrderGrowth(growth);
        c.setMemberId(memberId);
        return c;
    }

    private RefundContext run(RefundContext c) {
        when(dao.selectRefundContext(4L)).thenReturn(c);
        svc.refund(4L, "tester");
        return c;
    }

    @Test
    void fullRefundReversesTheExactOrderAmounts_once() {
        run(ctx("20.00", "20.00", 100, 50, 7L));

        // 整单退 ⇒ 比例恰为 1 ⇒ 逐值等于订单原始值（⛔ 不走除法，不引舍入）
        verify(memberService, times(1)).reverseIntegrationAndGrowth(7L, 100, 50);
        verify(dao, times(1)).markRefundSuccessOnce(4L);
    }

    @Test
    void partialRefundReversesProportionally() {
        run(ctx("5.00", "20.00", 100, 50, 7L));

        // 5/20 = 1/4 ⇒ 积分 25；成长值 12.5 → HALF_UP → 13
        verify(memberService, times(1)).reverseIntegrationAndGrowth(7L, 25, 13);
    }

    @Test
    void lostCasReversesNothing() {
        // 🔴 幂等口径：CAS 抢输（refund_status 已经是 1）⇒ 这笔副作用一次都不许跑
        when(dao.markRefundSuccessOnce(anyLong())).thenReturn(0);
        run(ctx("20.00", "20.00", 100, 50, 7L));

        verify(memberService, never()).reverseIntegrationAndGrowth(any(), any(), any());
    }

    @Test
    void reversalFailureDoesNotBreakTheRefund() {
        // 钱已经出门 ⇒ 冲销炸了也只许记一条 warn（AGENTS「副作用不许打断主流程」；与券那半同口径）
        doThrow(new RuntimeException("冲销炸了")).when(memberService)
                .reverseIntegrationAndGrowth(any(), any(), any());

        assertDoesNotThrow(() -> run(ctx("20.00", "20.00", 100, 50, 7L)));
        verify(memberService, times(1)).reverseIntegrationAndGrowth(7L, 100, 50);
    }

    @Test
    void missingMemberSkipsTheReversalWithoutError() {
        // 订单读不到（memberId 为 null）⇒ 跳过 + 记 warn，⛔ 不猜、也不按 0 冲一条无主记录
        assertDoesNotThrow(() -> run(ctx("20.00", "20.00", 100, 50, null)));
        verify(memberService, never()).reverseIntegrationAndGrowth(any(), any(), any());
    }

    @Test
    void zeroPointsOrderReversesZero() {
        // 秒杀单那类 integration/growth=0：照旧调一次、但传的是 0（空操作），⛔ 不给它开第二条路
        run(ctx("20.00", "20.00", 0, 0, 7L));

        verify(memberService, times(1)).reverseIntegrationAndGrowth(7L, 0, 0);
    }
}
