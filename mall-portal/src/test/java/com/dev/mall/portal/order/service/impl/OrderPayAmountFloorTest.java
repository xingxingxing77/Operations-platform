package com.dev.mall.portal.order.service.impl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.model.OmsOrder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证订单应付金额不允许算成负数。
 *
 * <p>为什么这一处值得单独测：{@code calcPayAmount} 是试算与下单共用的唯一计算入口
 * （{@code OmsPortalOrderServiceImpl.calcAmountOf} 只在这里给 {@code payAmount} 赋值）。
 * 券的使用门槛是存在的，但那是 {@code sms_coupon.min_point} 比在
 * {@code UmsMemberCouponServiceImpl.listCart:118-151}，管的是「够不够资格用这张券」；
 * 而「减完之后不许是负数」这一条改前没有任何一处负责 ——
 * 一张 {@code min_point=0} 而面额高于本单总额的券就能把 {@code payAmount} 做成负数
 * （曾观察到的 {@code totalAmount=0.01 / payAmount=-199.99} 还叠加了第二个原因：
 * 购物车行的价格当时由客户端说了算，那一半已先在 {@code OmsCartItemServiceImpl} 修掉）。
 *
 * <p>不启动容器：这一层是纯算术，不需要任何 mapper，所以用 {@code ReflectionTestUtils} 直接调用私有方法 ——
 * 比为了可测性把私有方法改成公有更省事，也更贴近「验证的是这道金额下限，而不是某个新加的接缝」。
 */
class OrderPayAmountFloorTest {

    private final OmsPortalOrderServiceImpl service = new OmsPortalOrderServiceImpl();

    private OmsOrder order(String total, String promotion, String coupon, String integration) {
        OmsOrder order = new OmsOrder();
        order.setTotalAmount(new BigDecimal(total));
        order.setFreightAmount(BigDecimal.ZERO);
        order.setPromotionAmount(new BigDecimal(promotion));
        order.setCouponAmount(new BigDecimal(coupon));
        order.setIntegrationAmount(new BigDecimal(integration));
        return order;
    }

    private BigDecimal pay(OmsOrder order) {
        return ReflectionTestUtils.invokeMethod(service, "calcPayAmount", order);
    }

    @Test
    @DisplayName("P-25 阳性对照：正常单照旧算得出数（否则下面那条「被拒」是恒真的假绿）")
    void normalOrderStillComputesTheSameNumber() {
        assertThat(pay(order("100.00", "10.00", "20.00", "5.00"))).isEqualByComparingTo("65.00");
    }

    @Test
    @DisplayName("P-25 边界：优惠把金额做到正好 0 ⇒ 放行（0 元单不是异常，别把全额抵扣那种配置判成 bug）")
    void zeroPayAmountIsAllowed() {
        assertThatCode(() -> pay(order("20.00", "0.00", "20.00", "0.00"))).doesNotThrowAnyException();
        assertThat(pay(order("20.00", "0.00", "20.00", "0.00"))).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("P-25 判据：券面额大于订单额 ⇒ 这一单出不了这道门，而不是把负额写进库")
    void couponBiggerThanOrderIsRefusedInsteadOfNegativeOrder() {
        assertThatThrownBy(() -> pay(order("0.01", "0.00", "200.00", "0.00")))
                .isInstanceOf(ApiException.class)
                .hasMessage("本单优惠后金额为负数，优惠与订单金额不匹配，请重新结算");
    }

    @Test
    @DisplayName("P-25 判据：促销 + 券 + 积分叠出来的负数同样挡（闸在合计上，不在某一种优惠上）")
    void stackedDeductionsGoingNegativeAreRefusedToo() {
        assertThatThrownBy(() -> pay(order("50.00", "30.00", "15.00", "10.00")))
                .isInstanceOf(ApiException.class);
        // 同一条算式只把积分那一笔改成不越界（50-30-15-4=1）就必须放行：拒绝的条件是「合计为负」，不是「用了积分」
        assertThatCode(() -> pay(order("50.00", "30.00", "15.00", "4.00"))).doesNotThrowAnyException();
    }
}
