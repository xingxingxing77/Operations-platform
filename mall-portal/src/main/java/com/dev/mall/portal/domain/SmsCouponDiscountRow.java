package com.dev.mall.portal.domain;

import java.math.BigDecimal;

/**
 * 批154 · 折扣券读侧的一行（{@code sms_coupon.id} + {@code sms_coupon.discount}）。
 *
 * <p>⛔ 只用于**守卫式**读口：列不在的库里这条语句根本不会被调用（先探列）。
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
