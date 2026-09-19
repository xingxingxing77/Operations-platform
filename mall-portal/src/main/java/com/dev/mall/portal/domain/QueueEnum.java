package com.dev.mall.portal.domain;

import lombok.Getter;

/**
 * 消息队列枚举配置
 */
@Getter
public enum QueueEnum {
    /**
     * 消息通知队列
     */
    QUEUE_ORDER_CANCEL("mall.order.direct", "mall.order.cancel", "mall.order.cancel"),
    /**
     * 消息通知ttl队列
     */
    QUEUE_TTL_ORDER_CANCEL("mall.order.direct.ttl", "mall.order.cancel.ttl", "mall.order.cancel.ttl"),
    /**
     * 秒杀订单超时取消队列
     */
    QUEUE_SECKILL_CANCEL("mall.seckill.direct", "mall.seckill.cancel", "mall.seckill.cancel"),
    /**
     * 秒杀订单超时取消延迟队列
     */
    QUEUE_TTL_SECKILL_CANCEL("mall.seckill.direct.ttl", "mall.seckill.cancel.ttl", "mall.seckill.cancel.ttl");

    /**
     * 交换名称
     */
    private String exchange;
    /**
     * 队列名称
     */
    private String name;
    /**
     * 路由键
     */
    private String routeKey;

    QueueEnum(String exchange, String name, String routeKey) {
        this.exchange = exchange;
        this.name = name;
        this.routeKey = routeKey;
    }
}
