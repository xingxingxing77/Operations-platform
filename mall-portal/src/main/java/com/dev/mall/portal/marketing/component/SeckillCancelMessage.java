package com.dev.mall.portal.marketing.component;

import lombok.Data;

/**
 * 秒杀超时取消消息体。除 memberId 外每个字段都要有消费方（见实施计划 §2.3），
 * 消费端不得回读请求上下文，所以用户与回补坐标必须全部显式带过来。
 */
@Data
public class SeckillCancelMessage {
    private Long orderId;
    private String orderSn;
    private Long memberId;
    private Long sessionId;
    private Long productId;
    private Integer quantity;
    private String idempotencyKey;
    private String traceId;
    private Long createdAt;
}
