package com.dev.mall.portal.marketing.dto;

import java.math.BigDecimal;

/**
 * 优惠券折扣读侧的一行投影（{@code sms_coupon.id} + {@code sms_coupon.discount}）。
 *
 * <p>只用于守卫式读口：查询前会先探测库里是否存在 {@code discount} 列，缺列的库上这条语句根本不会被调用。
 */
public class SmsCouponDiscountRow {

    private Long couponId;
    private BigDecimal discount;

    public Long getCouponId() {
        return couponId;
    }

    public void setCouponId(Long couponId) {
        this.couponId = couponId;
    }

    public BigDecimal getDiscount() {
        return discount;
    }

    public void setDiscount(BigDecimal discount) {
        this.discount = discount;
    }
}
