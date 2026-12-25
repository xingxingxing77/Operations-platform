package com.dev.mall.portal.order.service.impl;

import com.dev.mall.mapper.UmsIntegrationConsumeSettingMapper;
import com.dev.mall.model.UmsIntegrationConsumeSetting;
import com.dev.mall.model.UmsMember;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * 「优惠券与积分互斥」的四格全矩阵测试，开关列是 `ums_integration_consume_setting.coupon_status`
 * （列注释「是否可以和优惠券同用；0->不可以；1->可以」，种子数据 `mall.sql` 里为 1）。
 *
 * <p>实现位置在 `OmsPortalOrderServiceImpl` 的私有方法 {@code getUseIntegrationAmount}，
 * 规则是「本次下单带了优惠券 且 couponStatus==0 ⇒ 积分抵扣额返回 0」。
 * 夹具形态照 {@code OrderPayAmountFloorTest}：直接 new 真实 service，用反射调私有方法，不启动容器。
 *
 * <p>四格 = (couponStatus ∈ {0,1}) × (hasCoupon ∈ {true,false}) 全覆盖，两条"放行"格是"拒"格的对照：
 * 只测拒绝那一格时，把条件写反、或者写成"只要带优惠券就一律拒绝积分"，测试也照样通过；
 * 补上"couponStatus=0 但不带券仍放行"和"couponStatus=1 带券也放行"两格，才能钉住被拒的确实是券与积分的组合。
 */
class CouponIntegrationExclusionTest {

    private final OmsPortalOrderServiceImpl service = new OmsPortalOrderServiceImpl();

    private UmsIntegrationConsumeSettingMapper settingMapper;

    @BeforeEach
    void install() {
        settingMapper = Mockito.mock(UmsIntegrationConsumeSettingMapper.class);
        ReflectionTestUtils.setField(service, "integrationConsumeSettingMapper", settingMapper);
    }

    /**
     * 同一组数字只换 (hasCoupon, couponStatus)：1000 分 / 200 元单 / 会员持 5000 分 / useUnit=100 / max=50%。
     * 放行的答案是 **10.00**（1000/100），被互斥拒掉的答案是 **0**。其余闸门全部放得过，专测互斥那一条。
     */
    private BigDecimal deduction(boolean hasCoupon, int couponStatus) {
        UmsIntegrationConsumeSetting setting = new UmsIntegrationConsumeSetting();
        setting.setCouponStatus(couponStatus);
        setting.setUseUnit(100);
        setting.setMaxPercentPerOrder(50);
        when(settingMapper.selectByPrimaryKey(1L)).thenReturn(setting);

        UmsMember member = new UmsMember();
        member.setIntegration(5000);
        return ReflectionTestUtils.invokeMethod(service, "getUseIntegrationAmount",
                1000, new BigDecimal("200.00"), member, hasCoupon);
    }

    @Test
    @DisplayName("批222 判据①：coupon_status=0 且**带券** ⇒ 拒积分（返回 0）")
    void excludedWhenCouponPresent() {
        assertThat(deduction(true, 0)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("批222 判据②（阳性对照）：coupon_status=1 且带券 ⇒ 放行，抵 10.00")
    void allowedWhenStatusAllows() {
        assertThat(deduction(true, 1)).isEqualByComparingTo("10.00");
    }

    @Test
    @DisplayName("批222 判据③（拒的是组合的另一半）：coupon_status=0 但**不带券** ⇒ 照放行 10.00")
    void notExcludedWithoutCoupon() {
        assertThat(deduction(false, 0)).isEqualByComparingTo("10.00");
    }

    @Test
    @DisplayName("批222 判据④（第四格）：coupon_status=1 且不带券 ⇒ 放行 10.00")
    void allowedWithoutCoupon() {
        assertThat(deduction(false, 1)).isEqualByComparingTo("10.00");
    }
}
