package com.dev.mall.portal.dao;

import com.dev.mall.portal.domain.SmsCouponDiscountRow;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 批154 · {@code sms_coupon.discount} 的**守卫式读口**（钱路要看见折扣，配方 = 纸面
 * {@code docs/backend/ai-marketing-discount-change-order.md} §8.2，与批153 的写口同形）。
 *
 * <p>🔴 为什么不能把 {@code c.discount} 加进 {@code SmsCouponHistoryDao.getDetailList} 的列清单：
 * 那条 SQL 是**无条件**执行的（每次 {@code listCart} 都会跑）⇒ 未迁移库（这一列还不存在）上
 * **每一次券列表/下单**都会 {@code Unknown column 'discount'}。
 * ⇒ 这里先探列（{@link #countDiscountColumn()} 查 {@code information_schema}，**不引用该列本身**），
 * 列在才走 {@link #selectDiscounts(List)}。
 */
public interface SmsCouponDiscountDao {

    /** 当前库里 {@code sms_coupon.discount} 在不在（1/0）。不碰业务表，未迁移库上也能安全问。 */
    int countDiscountColumn();

    /** 按券 id 批取折扣值（只有探明列存在之后才会被调用）。 */
    List<SmsCouponDiscountRow> selectDiscounts(@Param("ids") List<Long> ids);
}
