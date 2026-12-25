package com.dev.mall.portal.marketing.dto;

import lombok.Data;

/**
 * 「我的秒杀」。status：NONE / ORDERED / IN_FLIGHT / SOLD_OUT_CONFIRMED；
 * ORDERED 时必须带 orderStatus，否则前端分不清「去支付」与「已被超时取消」（F4）
 */
@Data
public class SeckillMine {
    private String status;
    private String orderStatus;
    private Long orderId;
    private String orderSn;
    private Long payDeadline;
}
