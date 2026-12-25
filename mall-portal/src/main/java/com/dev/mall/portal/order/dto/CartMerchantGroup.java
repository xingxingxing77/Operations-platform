package com.dev.mall.portal.order.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 购物车按商家分组后的一组：商家只有 id 与展示名，items 沿用带促销与可购性标记的购物车行，
 * subtotal 是本组券前小计（商品价 − 活动优惠）× 数量之和。
 */
@Data
public class CartMerchantGroup {
    private Long merchantId;
    private String merchantName;
    private List<CartPromotionItem> items;
    private BigDecimal subtotal;
}
