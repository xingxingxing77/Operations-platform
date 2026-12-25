package com.dev.mall.portal.order.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 结算页试算结果。
 *
 * <p>与 {@code generateConfirmOrder} 的区别是本对象存在的意义：后者算的是
 * {@code total − promotion}，<b>不减券也不减积分</b>（券和积分只在下单那一刻才计入），所以结算页
 * 显示的"应付"从来不是最终应付。本对象由下单同一段计算逻辑（{@code OmsPortalOrderServiceImpl#calcAmountOf}）
 * 产出，因此 {@code payAmount} 与下单后 {@code oms_order.pay_amount} 逐分相等是结构保证。
 *
 * <p>所有金额单位都是"元"，{@code BigDecimal} 原样返回（不做 2 位截断，四舍五入由前端展示层决定）；
 * {@code integration} 是<b>本次实际抵扣掉的积分数</b>（不是用户请求使用的那个值——规则判定不可用时它是 0）。
 */
@Data
@Schema(title = "OrderAmountVo", description = "券后/积分后的应付试算")
public class OrderAmountVo {

    @Schema(title = "商品总额（促销后）")
    private BigDecimal totalAmount;

    @Schema(title = "运费（当前实现恒 0）")
    private BigDecimal freightAmount;

    @Schema(title = "促销优惠合计")
    private BigDecimal promotionAmount;

    @Schema(title = "优惠券抵扣合计")
    private BigDecimal couponAmount;

    @Schema(title = "积分抵扣金额（元）")
    private BigDecimal integrationAmount;

    @Schema(title = "实际抵扣掉的积分数")
    private Integer integration;

    @Schema(title = "应付金额 = total + freight − promotion − coupon − integration")
    private BigDecimal payAmount;

    @Schema(title = "按商家分组的结算预览（组小计与购物车分组一致，券额分摊到明细）")
    private List<SettlementMerchantGroup> merchantGroups;
}
