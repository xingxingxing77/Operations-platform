package com.dev.mall.portal.seckill.dto;

import lombok.Data;

/**
 * 通行证与抢单入参。前端只传单个 seckillGoodsId（B1），场次与商品由后端从 relation 反查
 */
@Data
public class SeckillGrabParam {
    private Long seckillGoodsId;
    private Integer quantity;
    private Long memberReceiveAddressId;
    private Integer payType;
    private String idempotencyKey;
    /** P-18b（D67 同一套口径）：订单来源位，**可选** —— `0->PC订单 / 1->app订单`；不传 = 保持历史默认 1。 */
    private Integer sourceType;
}
