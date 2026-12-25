package com.dev.mall.portal.order.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 结算确认/试算按商家分组的汇总。
 *
 * <p>subtotal 是券前小计（totalAmount − promotionAmount），与购物车分组 subtotal 同口径；
 * payAmount 是扣完券与积分后的该组应付；freightAmount 第一版恒 0（父单运费默认 0，按商家分摊随 MT4 子单落地）。
 * items 内每条明细都带自己的 couponAmount，券额可追溯。
 */
@Data
public class SettlementMerchantGroup {
    private Long merchantId;
    private String merchantName;
    private BigDecimal totalAmount;
    private BigDecimal promotionAmount;
    private BigDecimal couponAmount;
    private BigDecimal integrationAmount;
    private BigDecimal freightAmount;
    private BigDecimal subtotal;
    private BigDecimal payAmount;
    private List<SettlementItem> items;
}
