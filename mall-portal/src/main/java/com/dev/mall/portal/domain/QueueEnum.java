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
     * 普通订单取消消费队列的**死信三件套**（`T-18`，2026-10-11 补，与秒杀那套同形）：交换机 {@code mall.order.dlx}
     * + 队列 {@code mall.order.cancel.dlq} + 路由键 {@code mall.order.cancel.failed}。消费端重试耗尽后消息落这里，
     * 而不是被静默丢弃或热循环。
     */
    QUEUE_ORDER_CANCEL_DLX("mall.order.dlx", "mall.order.cancel.dlq", "mall.order.cancel.failed"),
    /**
     * 秒杀订单超时取消队列
     */
    QUEUE_SECKILL_CANCEL("mall.seckill.direct", "mall.seckill.cancel", "mall.seckill.cancel"),
    /**
     * 秒杀订单超时取消延迟队列
     */
    QUEUE_TTL_SECKILL_CANCEL("mall.seckill.direct.ttl", "mall.seckill.cancel.ttl", "mall.seckill.cancel.ttl"),
    /**
     * 秒杀取消消费队列的**死信**三件套：交换机 {@code mall.seckill.dlx} + 队列 {@code mall.seckill.cancel.dlq}
     * + 路由键 {@code mall.seckill.cancel.failed}。消费端重试耗尽后消息落这里，而不是被静默丢弃或热循环。
     */
    QUEUE_SECKILL_CANCEL_DLX("mall.seckill.dlx", "mall.seckill.cancel.dlq", "mall.seckill.cancel.failed");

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
