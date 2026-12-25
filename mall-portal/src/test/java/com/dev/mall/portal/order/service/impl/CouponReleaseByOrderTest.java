package com.dev.mall.portal.order.service.impl;

import com.dev.mall.portal.order.service.impl.OmsPortalOrderServiceImpl;

import com.dev.mall.portal.order.dto.OmsOrderDetail;
import com.dev.mall.mapper.OmsOrderItemMapper;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsOrderSettingMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderSetting;
import com.dev.mall.portal.marketing.dao.PortalCouponDao;
import com.dev.mall.portal.order.dao.PortalOrderDao;
import com.dev.mall.portal.marketing.dao.SmsCouponHistoryDao;
import com.dev.mall.mapper.SmsCouponHistoryMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 订单取消/超时后按 order_id 归还已用优惠券（{@code OmsPortalOrderServiceImpl#returnCouponByOrder}）。
 *
 * <p>历史缺陷：取消与超时两支都走 {@code updateCouponStatus(couponId, memberId, 0, null, null)}，
 * 按（会员, 券模板, 已使用）取 {@code get(0)} 再改。同一张券模板允许领多张（{@code per_limit>1}，
 * {@code insertHistoryIfQuotaLeft} 明确支持多领）且分别挂在两张在途订单上时，取消 A 单改掉的可能是
 * B 单那张券：B 单的折扣还留在订单上，券却回到"未使用"可以再用一次，而 A 单自己的那张仍挂着"已使用"。
 * 现在两支共用退款链路既有的 {@code PortalCouponDao.returnUsedCouponByOrder}（条件只有
 * order_id + use_status=1，use_status 变化后重复调用更新 0 行，天然幂等）。
 *
 * <p>为避免断言恒真，两类断言缺一不可：一是按订单粒度的归还必须以正确的 orderId 被调用；
 * 二是旧的按（会员, 券模板）逐条改写的 mapper 路径一次都不能被调用（只断前者时两条路径并存也能通过）。
 * 下单核销选券保持"取第一条"是合法的（选哪张都等价），见方法注释，不要顺手改成订单粒度。
 */
class CouponReleaseByOrderTest {

    private static final long ORDER_ID = 500L;
    private static final long MEMBER_ID = 7L;
    private static final long COUPON_ID = 20L;

    private OmsPortalOrderServiceImpl service;
    private OmsOrderMapper orderMapper;
    private OmsOrderItemMapper orderItemMapper;
    private SmsCouponHistoryMapper couponHistoryMapper;
    private SmsCouponHistoryDao couponHistoryDao;
    private PortalCouponDao portalCouponDao;
    private PortalOrderDao portalOrderDao;
    private OmsOrderSettingMapper orderSettingMapper;

    @BeforeEach
    void setUp() {
        service = new OmsPortalOrderServiceImpl();
        orderMapper = mock(OmsOrderMapper.class);
        orderItemMapper = mock(OmsOrderItemMapper.class);
        couponHistoryMapper = mock(SmsCouponHistoryMapper.class);
        couponHistoryDao = mock(SmsCouponHistoryDao.class);
        portalCouponDao = mock(PortalCouponDao.class);
        portalOrderDao = mock(PortalOrderDao.class);
        orderSettingMapper = mock(OmsOrderSettingMapper.class);
        ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        ReflectionTestUtils.setField(service, "orderItemMapper", orderItemMapper);
        ReflectionTestUtils.setField(service, "couponHistoryMapper", couponHistoryMapper);
        ReflectionTestUtils.setField(service, "couponHistoryDao", couponHistoryDao);
        ReflectionTestUtils.setField(service, "portalCouponDao", portalCouponDao);
        ReflectionTestUtils.setField(service, "portalOrderDao", portalOrderDao);
        ReflectionTestUtils.setField(service, "orderSettingMapper", orderSettingMapper);
        ReflectionTestUtils.setField(service, "transactionManager",
                mock(org.springframework.transaction.PlatformTransactionManager.class));
        // L1b 事实记录器默认关闭（mock.isEnabled()=false）
        ReflectionTestUtils.setField(service, "tradeFactRecorder",
                mock(com.dev.mall.portal.ops.component.TradeFactRecorder.class));
        ReflectionTestUtils.setField(service, "orderSplitService",
                mock(com.dev.mall.portal.order.service.OrderSplitService.class));
        when(orderItemMapper.selectByExample(any())).thenReturn(new ArrayList<>());
        when(portalCouponDao.returnUsedCouponByOrder(anyLong())).thenReturn(1);
    }

    private static OmsOrder order(Long couponId) {
        OmsOrder o = new OmsOrder();
        o.setId(ORDER_ID);
        o.setMemberId(MEMBER_ID);
        o.setStatus(0);
        o.setDeleteStatus(0);
        o.setCouponId(couponId);
        return o;
    }

    @Test
    @DisplayName("判据①a：会员取消 ⇒ 按 orderId 归还，且旧的 mapper 逐条改写路径一次都不碰")
    void memberCancelReleasesByOrderId() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of(order(COUPON_ID)));
        when(orderMapper.updateByExampleSelective(any(), any())).thenReturn(1);

        service.cancelOrder(ORDER_ID, MEMBER_ID);

        verify(portalCouponDao).returnUsedCouponByOrder(ORDER_ID);
        verify(couponHistoryMapper, never()).selectByExample(any());
        verify(couponHistoryMapper, never()).updateByPrimaryKey(any());
    }

    @Test
    @DisplayName("判据①b：没用券的单 ⇒ 不去碰券（couponId 为 NULL 时早退，orderId 那句不该被叫）")
    void orderWithoutCouponTouchesNothing() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of(order(null)));
        when(orderMapper.updateByExampleSelective(any(), any())).thenReturn(1);

        service.cancelOrder(ORDER_ID, MEMBER_ID);

        verify(portalCouponDao, never()).returnUsedCouponByOrder(anyLong());
        verify(couponHistoryMapper, never()).updateByPrimaryKey(any());
    }

    @Test
    @DisplayName("判据①c：超时取消那一支（cancelTimeOutOrder）同样走订单粒度 —— 它曾是同一个 bug")
    void timeoutCancelReleasesByOrderId() {
        OmsOrderSetting setting = new OmsOrderSetting();
        setting.setNormalOrderOvertime(1800);
        when(orderSettingMapper.selectByPrimaryKey(1L)).thenReturn(setting);
        OmsOrderDetail detail = new OmsOrderDetail();
        detail.setId(ORDER_ID);
        detail.setMemberId(MEMBER_ID);
        detail.setCouponId(COUPON_ID);
        detail.setOrderItemList(new ArrayList<>());
        when(portalOrderDao.getTimeOutOrders(anyInt(), any())).thenReturn(List.of(detail));
        when(portalOrderDao.updateOrderStatus(any(), anyInt(), anyInt())).thenReturn(1);
        when(((org.springframework.transaction.PlatformTransactionManager)
                ReflectionTestUtils.getField(service, "transactionManager")).getTransaction(any()))
                .thenReturn(new SimpleTransactionStatus());

        assertEquals(1, service.cancelTimeOutOrder());

        verify(portalCouponDao).returnUsedCouponByOrder(ORDER_ID);
        verify(couponHistoryMapper, never()).updateByPrimaryKey(any());
    }

    @Test
    @DisplayName("判据①d（阳性对照）：状态 CAS 拿到 0 行时不放券（并发已支付 ⇒ 一行都不该归还）")
    void casLosingBranchReleasesNothing() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of(order(COUPON_ID)));
        when(orderMapper.updateByExampleSelective(any(), any())).thenReturn(0);

        service.cancelOrder(ORDER_ID, MEMBER_ID);

        verify(portalCouponDao, never()).returnUsedCouponByOrder(anyLong());
    }
}
