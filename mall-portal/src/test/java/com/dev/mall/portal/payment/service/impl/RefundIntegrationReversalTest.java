package com.dev.mall.portal.payment.service.impl;

import com.dev.mall.portal.shared.constant.IntegrationChangeSource;
import com.dev.mall.portal.marketing.dao.PortalCouponDao;
import com.dev.mall.portal.payment.dao.PortalPaymentDao;
import com.dev.mall.portal.aftersale.dto.RefundContext;
import com.dev.mall.portal.member.service.UmsMemberService;
import com.dev.mall.portal.payment.service.impl.AlipayRefundServiceImpl;
import com.dev.mall.portal.aftersale.channel.RefundChannel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 退款成功时对积分/成长值做同笔冲销的单元测试（纯 Mockito，不起任何服务）。
 *
 * <p>补上的缺口：退款链路原先从来没有积分/成长值冲销——钱退了，当初挣的分还留在会员账上。
 * 冲销挂在 {@code markRefunded} 之后执行，且"只跑一次"由 {@code markRefundSuccessOnce}
 * 这条 CAS 更新保证（更新影响行数为 1 才代表本实例抢到了这笔退款的成功标记权）。
 *
 * <p>三条主测试分别验证：冲销一次到位（整单退按订单原始值、部分退按退款比例）；
 * 重复回调不冲第二次（CAS 抢输时一次都不冲）；冲销失败不阻断退款主流程。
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
        // 让退款流程能走到"退款成功"的最小装配：退款单绑定成功、通道返回成功、CAS 更新成功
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

        // 整单退时退款比例恰为 1，冲销值逐项等于订单原始值（不走除法，不引入舍入）
        verify(memberService, times(1)).reverseIntegrationAndGrowth(
                eq(7L), eq(100), eq(50), eq(IntegrationChangeSource.REFUND_REVERSAL), anyString());
        verify(dao, times(1)).markRefundSuccessOnce(4L);
    }

    @Test
    void partialRefundReversesProportionally() {
        run(ctx("5.00", "20.00", 100, 50, 7L));

        // 退款比例 5/20 = 1/4：积分 100 的 1/4 是 25；成长值 50 的 1/4 是 12.5，按 HALF_UP 进到 13
        verify(memberService, times(1)).reverseIntegrationAndGrowth(
                eq(7L), eq(25), eq(13), eq(IntegrationChangeSource.REFUND_REVERSAL), anyString());
    }

    @Test
    void lostCasReversesNothing() {
        // 幂等约束：CAS 抢输（refund_status 已是 1，说明这笔退款已被处理）时，冲销这一副作用一次都不许执行
        when(dao.markRefundSuccessOnce(anyLong())).thenReturn(0);
        run(ctx("20.00", "20.00", 100, 50, 7L));

        verify(memberService, never()).reverseIntegrationAndGrowth(any(), any(), any(), anyInt(), any());
    }

    @Test
    void reversalFailureDoesNotBreakTheRefund() {
        // 退款资金已经成功出账，冲销失败只允许记一条 warn 日志，不许打断主流程（与优惠券返还的处理一致）
        doThrow(new RuntimeException("冲销炸了")).when(memberService)
                .reverseIntegrationAndGrowth(any(), any(), any(), anyInt(), any());

        assertDoesNotThrow(() -> run(ctx("20.00", "20.00", 100, 50, 7L)));
        verify(memberService, times(1)).reverseIntegrationAndGrowth(
                eq(7L), eq(100), eq(50), eq(IntegrationChangeSource.REFUND_REVERSAL), anyString());
    }

    @Test
    void missingMemberSkipsTheReversalWithoutError() {
        // 退款上下文里 memberId 为 null（读不到订单归属）时跳过冲销并记 warn，不猜测归属、也不按 0 冲一条无主记录
        assertDoesNotThrow(() -> run(ctx("20.00", "20.00", 100, 50, null)));
        verify(memberService, never()).reverseIntegrationAndGrowth(any(), any(), any(), anyInt(), any());
    }

    @Test
    void zeroPointsOrderReversesZero() {
        // 秒杀单这类 integration/growth=0 的订单：照常调用一次冲销、只是传 0（空操作），不为它单独开一条跳过路径
        run(ctx("20.00", "20.00", 0, 0, 7L));

        verify(memberService, times(1)).reverseIntegrationAndGrowth(
                eq(7L), eq(0), eq(0), eq(IntegrationChangeSource.REFUND_REVERSAL), anyString());
    }
}
