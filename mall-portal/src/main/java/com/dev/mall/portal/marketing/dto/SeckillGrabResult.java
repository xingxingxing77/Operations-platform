package com.dev.mall.portal.marketing.dto;

import lombok.Data;

/**
 * 抢秒杀结果。status 一次冻结（前端计划 §3.1）：
 * SUCCESS / SOLD_OUT / LIMITED / NO_PASS / NOT_STARTED / ENDED / FAILED
 */
@Data
public class SeckillGrabResult {
    private String status;
    private Long orderId;
    private String orderSn;
    private Integer remainStock;
    /**
     * Lua 原始码，便于排查：1/-1/-2/-3 与 -4/-5 的 Java 前置码
     */
    private Integer errorCode;
    private String message;
}
