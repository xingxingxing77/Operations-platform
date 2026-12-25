package com.dev.mall.portal.order.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 结算预览中的一条商品明细；price 是单件价，其余金额字段都是行合计（单件金额 × 数量）。
 */
@Data
public class SettlementItem {
    private Long cartId;
    private Long productId;
    private Long productSkuId;
    private String productName;
    private Integer quantity;
    private BigDecimal price;
    private BigDecimal promotionAmount;
    private BigDecimal couponAmount;
    private BigDecimal integrationAmount;
    private BigDecimal payAmount;
}
