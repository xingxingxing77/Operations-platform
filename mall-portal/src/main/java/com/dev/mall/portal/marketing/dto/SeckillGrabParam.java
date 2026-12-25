package com.dev.mall.portal.marketing.dto;

import lombok.Data;

/**
 * 秒杀抢单入参。前端只传单个 seckillGoodsId，对应的场次与商品由后端从秒杀商品关联表反查得出，
 * 不由前端指定。
 */
@Data
public class SeckillGrabParam {
    private Long seckillGoodsId;
    private Integer quantity;
    private Long memberReceiveAddressId;
    private Integer payType;
    private String idempotencyKey;
    /** 订单来源，可选：0 表示 PC 订单，1 表示 app 订单；不传时保持历史默认值 1。 */
    private Integer sourceType;
}
