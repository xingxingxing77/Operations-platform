package com.dev.mall.portal.order.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 购物车分组视图的顶层结构：groups 为各商家分组，totalSubtotal 等于各组 subtotal 之和。
 */
@Data
public class CartGroupResult {
    private List<CartMerchantGroup> groups;
    private BigDecimal totalSubtotal;
}
