package com.dev.mall.portal.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 会员领券时的库存（剩余张数）原子扣减
 */
public interface PortalCouponDao {
    /**
     * 带守卫地扣减一张优惠券名额。
     * 返回 0 表示已被别人领完或已过期/未到领取时间，调用方必须失败而不是继续写领取历史。
     */
    int decreaseCount(@Param("couponId") Long couponId);
}
