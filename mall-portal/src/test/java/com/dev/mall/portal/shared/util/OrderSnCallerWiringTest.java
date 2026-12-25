package com.dev.mall.portal.shared.util;

import com.dev.mall.portal.order.service.impl.OmsPortalOrderServiceImpl;

import com.dev.mall.model.OmsOrder;
import com.dev.mall.portal.marketing.component.SeckillOrderWriter;
import com.dev.mall.portal.shared.util.OrderSnSequence;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.text.SimpleDateFormat;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 判据：普通下单与秒杀下单两个调用方都接上了共享的 {@link OrderSnSequence}（R-P4-2）。
 *
 * <p>只验接线与号段拼装：序号由 mock 的计数器给出，确认两边都调用同一个 next(date)、
 * 拼出来的订单号格式仍是 8 位日期 + 2 位来源 + 2 位支付 + 6 位序号。恢复与重试逻辑在
 * {@code OrderSnSequenceTest} 里测。
 */
class OrderSnCallerWiringTest {

    private static final String TODAY = new SimpleDateFormat("yyyyMMdd").format(new Date());

    @Test
    @DisplayName("普通下单：generateOrderSn 走 OrderSnSequence.next 且号段格式不变")
    void normalOrderUsesSharedSequence() {
        OmsPortalOrderServiceImpl service = new OmsPortalOrderServiceImpl();
        OrderSnSequence sequence = Mockito.mock(OrderSnSequence.class);
        Mockito.when(sequence.next(Mockito.anyString())).thenReturn(42L);
        ReflectionTestUtils.setField(service, "orderSnSequence", sequence);

        OmsOrder order = new OmsOrder();
        order.setSourceType(1);
        order.setPayType(1);
        String sn = ReflectionTestUtils.invokeMethod(service, "generateOrderSn", order);

        assertThat(sn).isEqualTo(TODAY + "0101" + "000042");
        Mockito.verify(sequence).next(Mockito.eq(TODAY));
    }

    @Test
    @DisplayName("秒杀下单：generateOrderSn 走 OrderSnSequence.next 且号段格式不变")
    void seckillOrderUsesSharedSequence() {
        SeckillOrderWriter writer = new SeckillOrderWriter();
        OrderSnSequence sequence = Mockito.mock(OrderSnSequence.class);
        Mockito.when(sequence.next(Mockito.anyString())).thenReturn(42L);
        ReflectionTestUtils.setField(writer, "orderSnSequence", sequence);

        OmsOrder order = new OmsOrder();
        order.setSourceType(1);
        order.setPayType(1);
        String sn = ReflectionTestUtils.invokeMethod(writer, "generateOrderSn", order);

        assertThat(sn).isEqualTo(TODAY + "0101" + "000042");
        Mockito.verify(sequence).next(Mockito.eq(TODAY));
    }
}
