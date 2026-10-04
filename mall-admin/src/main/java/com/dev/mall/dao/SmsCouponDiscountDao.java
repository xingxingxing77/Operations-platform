package com.dev.mall.dao;

import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;

/**
 * 批153 · {@code sms_coupon.discount} 的**守卫式写口**（配方 = 纸面
 * {@code docs/backend/ai-marketing-discount-change-order.md} §8.2 甲案）。
 *
 * <p>🔴 为什么不走 MBG 的 {@code insert}/{@code updateByPrimaryKey}：那两条是**固定列清单**、**无条件引用**列，
 * 而这一列**不是所有库都有**（变更单 §2 的 DDL 只在云机 dev 库执行过）⇒ 把它们加上这一列，
 * 未迁移库上**每一次券查询/建券**都会 {@code Unknown column 'discount'}。所以这一列只在这里、
 * 且**只在探明列存在之后**才被引用（{@link #countDiscountColumn()} 本身不引用该列 ⇒ 未迁移库上也能安全问）。
 */
public interface SmsCouponDiscountDao {

    /** 当前库里 {@code sms_coupon.discount} 在不在（1/0）。查 {@code information_schema}，不碰业务表。 */
    int countDiscountColumn();

    /** 只写这一列（返回影响行数；调用方负责"必须先探明列存在"这条前置）。 */
    int updateDiscount(@Param("id") Long id, @Param("discount") BigDecimal discount);
}
