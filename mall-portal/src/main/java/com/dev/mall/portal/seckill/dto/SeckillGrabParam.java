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
}
