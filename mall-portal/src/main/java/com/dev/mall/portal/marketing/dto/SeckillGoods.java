package com.dev.mall.portal.marketing.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 秒杀商品（一行 relation 即「场次+商品」）。字段名对齐前端计划 §3.1 冻结契约。
 * productSkuId 等四个字段是实现细节：秒杀按商品维度建模，出货 SKU 取该商品最小 ID 的规格。
 */
@Data
public class SeckillGoods {
    private Long seckillGoodsId;
    private Long promotionId;
    private Long sessionId;
    private Long productId;
    private String productName;
    private String subTitle;
    private String pic;
    private BigDecimal price;
    private BigDecimal flashPromotionPrice;
    private Integer flashPromotionCount;
    private Integer flashPromotionLimit;
    private Integer remainingStock;
    private Long productSkuId;
    private String productSkuCode;
    private String productSn;
    private Long productCategoryId;
}
