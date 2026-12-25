package com.dev.mall.admin.marketing.dao;

import com.dev.mall.model.SmsCoupon;

import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.util.List;

/**
 * {@code sms_coupon.discount} 列的专用读写口。
 *
 * <p>不走 MBG 生成的 {@code insert}/{@code updateByPrimaryKey} 读写这一列：
 * 那两条 SQL 的列清单是固定的、无条件引用所有列，而 {@code discount} 列并非所有环境的库都已迁移存在。
 * 一旦把它加进 MBG 的列清单，未迁移的库上每一次券查询/建券都会抛 {@code Unknown column 'discount'}。
 * 因此对该列的引用全部收在本 Dao，且只在探明列存在之后才执行
 * （{@link #countDiscountColumn()} 本身不引用该列，未迁移的库上也能安全调用）。
 */
public interface SmsCouponDiscountDao {

    /** 当前库里 {@code sms_coupon.discount} 在不在（1/0）。查 {@code information_schema}，不碰业务表。 */
    int countDiscountColumn();

    /** 只写这一列（返回影响行数；调用方负责"必须先探明列存在"这条前置）。 */
    int updateDiscount(@Param("id") Long id, @Param("discount") BigDecimal discount);

    /**
     * 按券 id 批量取 {@code discount} 现值，只返回 {@code id} 与 {@code discount} 两列，不使用 {@code Base_Column_List}。
     *
     * <p>两个用途，都源于后台原有链路看不到这一列：
     * <ul>
     *   <li>读侧回显：{@code SmsCouponServiceImpl.list/getItem} 把折扣填进响应，后台才分得清这张券是哪种；</li>
     *   <li>写侧校验：改券时判断库里这张券当前是不是折扣券，拦住同时带抵扣金额与折扣两种优惠的券
     *       （见 {@code SmsCouponDiscountWriter}）。</li>
     * </ul>
     * 调用方必须先探明列存在（{@link #countDiscountColumn()}）：未迁移的库上执行本查询会抛 {@code Unknown column}。
     */
    List<SmsCoupon> selectDiscounts(@Param("ids") List<Long> ids);
}
