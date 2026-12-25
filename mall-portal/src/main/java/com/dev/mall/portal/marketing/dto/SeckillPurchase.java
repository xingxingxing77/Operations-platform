package com.dev.mall.portal.marketing.dto;

import lombok.Data;

import java.util.Date;

/**
 * 秒杀购买记录，对应表 oms_seckill_purchase
 */
@Data
public class SeckillPurchase {
    private Long id;
    private Long memberId;
    private Long sessionId;
    private Long productId;
    private Long productSkuId;
    private Long orderId;
    private String orderSn;
    private Integer quantity;
    private String idempotencyKey;
    private Integer cancelled;
    private Date createTime;
}
