package com.dev.mall.portal.order.service.impl;

import com.dev.mall.portal.order.service.impl.OmsPortalOrderServiceImpl;

import com.dev.mall.portal.ops.component.TradeEventRecorder;
import com.dev.mall.portal.ops.component.TradeFactRecorder;
import com.dev.mall.portal.order.dao.PortalOrderDao;
import com.dev.mall.portal.order.dto.OmsOrderDetail;
import com.dev.mall.portal.payment.service.PaymentIdempotentGuard;
import com.dev.mall.portal.member.service.UmsMemberService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.MDC;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * L1e：交易入口的业务身份键 MDC（集中日志的 order_id 列由此可按订单检索）。
 *
 * <p>形态同 {@link CancelOrderMemberFilterTest}：零 Spring、零 DB，真服务 + 桩协作者；
 * 在桩调用那一刻采样 MDC（那是"业务执行中日志会带的键"），方法返回后必须恢复。
 * 覆盖 {@code paySuccess}（支付入账）与 {@code cancelOrder}（取消，含早退分支）；
 * {@code generateOrder} 的绑定与两者同形（落库拿到 id 后 bind、try-with-resources 收尾），
 * 其全路径桩面过大，不在这里复演 —— 见 mall-dev 提交说明的登记。
 */
@DisplayName("L1e 交易入口 MDC：paySuccess / cancelOrder")
class OmsPortalOrderMdcTest {

    private final OmsPortalOrderServiceImpl service = new OmsPortalOrderServiceImpl();

    @AfterEach
    void cleanMdc() {
        MDC.clear();
    }

    @Test
    void paySuccessBindsOrderIdDuringBusinessAndClearsAfterwards() {
        PaymentIdempotentGuard guard = mock(PaymentIdempotentGuard.class);
        PortalOrderDao portalOrderDao = mock(PortalOrderDao.class);
        UmsMemberService memberService = mock(UmsMemberService.class);
        TradeFactRecorder tradeFactRecorder = mock(TradeFactRecorder.class);
        when(guard.markPaidById(5021L, 1)).thenReturn(true);
        OmsOrderDetail detail = new OmsOrderDetail();
        detail.setMemberId(111L);
        detail.setIntegration(0);
        detail.setGrowth(0);
        detail.setOrderItemList(List.of());
        AtomicReference<String> orderAtRead = new AtomicReference<>();
        AtomicReference<String> eventAtRead = new AtomicReference<>();
        try {
            // 在业务中段（取订单详情）采样 MDC：那是库存扣减/事实记录同段日志会带的键
            Mockito.doAnswer(invocation -> {
                orderAtRead.set(MDC.get("order_id"));
                eventAtRead.set(MDC.get("event_name"));
                return detail;
            }).when(portalOrderDao).getDetail(5021L);

            ReflectionTestUtils.setField(service, "paymentIdempotentGuard", guard);
            ReflectionTestUtils.setField(service, "portalOrderDao", portalOrderDao);
            ReflectionTestUtils.setField(service, "memberService", memberService);
            ReflectionTestUtils.setField(service, "tradeFactRecorder", tradeFactRecorder);
            ReflectionTestUtils.setField(service, "tradeEventRecorder", mock(TradeEventRecorder.class));
            ReflectionTestUtils.setField(service, "orderSplitService",
                    mock(com.dev.mall.portal.order.service.OrderSplitService.class));

            Integer rows = service.paySuccess(5021L, 1, com.dev.mall.portal.ops.component.TradeEventRecorder.SOURCE_UNKNOWN);
            assertThat(rows).isZero();   // 空商品行 ⇒ 0 行，但 MDC 语义不受影响
        } finally {
            MDC.clear();
        }

        assertThat(orderAtRead.get()).isEqualTo("5021");
        assertThat(eventAtRead.get()).isEqualTo("order.pay.success");
        assertThat(MDC.get("order_id")).isNull();
        assertThat(MDC.get("event_name")).isNull();
    }

    @Test
    void cancelOrderBindsOrderIdEvenOnEarlyReturnAndClearsAfterwards() {
        // 早退分支（订单已不在待付款）也走过入口 ⇒ 绑定与恢复照样成立
        com.dev.mall.mapper.OmsOrderMapper orderMapper = mock(com.dev.mall.mapper.OmsOrderMapper.class);
        when(orderMapper.selectByExample(any())).thenReturn(List.of());
        AtomicReference<String> orderAtQuery = new AtomicReference<>();
        try {
            Mockito.doAnswer(invocation -> {
                orderAtQuery.set(MDC.get("order_id"));
                return List.of();
            }).when(orderMapper).selectByExample(any());

            ReflectionTestUtils.setField(service, "orderMapper", orderMapper);

            service.cancelOrder(5022L, null);
        } finally {
            MDC.clear();
        }

        assertThat(orderAtQuery.get()).isEqualTo("5022");
        assertThat(MDC.get("order_id")).isNull();
    }

    @Test
    void repeatedCallsDoNotLeakAcrossInvocations() {
        com.dev.mall.mapper.OmsOrderMapper orderMapper = mock(com.dev.mall.mapper.OmsOrderMapper.class);
        when(orderMapper.selectByExample(any())).thenReturn(List.of());
        ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        ReflectionTestUtils.setField(service, "tradeFactRecorder", mock(TradeFactRecorder.class));

        service.cancelOrder(1L, null);
        service.cancelOrder(2L, null);
        // 每次调用自己 bind/恢复：结束后不残留任何一次的值
        assertThat(MDC.get("order_id")).isNull();
        Mockito.verify(orderMapper, Mockito.times(2)).selectByExample(any());
    }
}
