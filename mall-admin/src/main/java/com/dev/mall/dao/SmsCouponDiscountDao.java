package com.dev.mall.dao;

import com.dev.mall.model.SmsCoupon;

import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.util.List;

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

    /**
     * 批158 · 按券 id 批取 {@code discount} 现值（只回 {@code id + discount} 两格，⛔ 不走 {@code Base_Column_List}）。
     *
     * <p>用途有两个，都是「后台那条链原本看不见这一列」引出来的：
     * <ul>
     *   <li>读侧回显：{@code SmsCouponServiceImpl.list/getItem} 把折扣填进响应，后台才分得清这张券是哪种；</li>
     *   <li>写侧现值：改券时判断「库里这张券现在是不是折扣券」，拦住"两条腿"的券（见 {@code SmsCouponDiscountWriter}）。</li>
     * </ul>
     * 🔴 调用方必须先探明列存在（{@link #countDiscountColumn()}）——未迁移库上这一句会 {@code Unknown column}。
     */
    List<SmsCoupon> selectDiscounts(@Param("ids") List<Long> ids);
}
