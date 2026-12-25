package com.dev.mall.portal.marketing.dao;

import com.dev.mall.portal.marketing.dto.SmsCouponDiscountRow;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * {@code sms_coupon.discount} 列的守卫式读接口：先探测列是否存在，确认存在后才读折扣值。
 *
 * <p>为什么不能把 {@code c.discount} 直接加进 {@code SmsCouponHistoryDao.getDetailList} 的列清单：
 * 那条 SQL 是无条件执行的（每次 {@code listCart} 都会跑），在尚未加列的旧库上，
 * 每一次券列表/下单都会报 {@code Unknown column 'discount'}。
 * 因此这里先用 {@link #countDiscountColumn()} 查 {@code information_schema}（该查询不引用 discount 列本身），
 * 列存在后才调用 {@link #selectDiscounts(List)}。
 */
public interface SmsCouponDiscountDao {

    /** 当前库中是否存在 {@code sms_coupon.discount} 列（1/0）。只查 information_schema、不碰业务表，旧库上也可安全调用。 */
    int countDiscountColumn();

    /** 按券 id 批量取折扣值。只在确认列存在后才会被调用。 */
    List<SmsCouponDiscountRow> selectDiscounts(@Param("ids") List<Long> ids);
}
