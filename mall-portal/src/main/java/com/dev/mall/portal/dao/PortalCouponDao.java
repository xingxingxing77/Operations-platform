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

    /**
     * 「还有剩余限领额度才插入」的原子领取记录，perLimit 为 null 表示不限领。
     * 返回 0 表示该会员在此券上的已领张数达到 perLimit（限领判定与写入同一条语句完成，
     * 不需要给 sms_coupon_history 加唯一约束 —— 那张表的 perLimit 可以大于 1，唯一约束会改坏正常业务）。
     */
    int insertHistoryIfQuotaLeft(@Param("couponId") Long couponId,
                                 @Param("memberId") Long memberId,
                                 @Param("couponCode") String couponCode,
                                 @Param("memberNickname") String memberNickname,
                                 @Param("perLimit") Integer perLimit);
}
