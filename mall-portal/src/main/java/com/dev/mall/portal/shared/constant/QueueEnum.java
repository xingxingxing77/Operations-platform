package com.dev.mall.portal.shared.constant;

import lombok.Getter;

/**
 * 消息队列枚举配置：集中定义 RabbitMQ 的交换机、队列与路由键三元组，供声明方（RabbitMqConfig）与消费方共用
 */
@Getter
public enum QueueEnum {
    /**
     * 消息通知队列
     */
    QUEUE_ORDER_CANCEL("mall.order.direct", "mall.order.cancel", "mall.order.cancel"),
    /**
     * 订单取消的延迟队列：消息先进入该队列等待 TTL 过期，到期后经死信转发进 {@link #QUEUE_ORDER_CANCEL}，实现延迟消费
     */
    QUEUE_TTL_ORDER_CANCEL("mall.order.direct.ttl", "mall.order.cancel.ttl", "mall.order.cancel.ttl"),
    /**
     * 订单取消队列的死信三件套：交换机 {@code mall.order.dlx}
     * + 队列 {@code mall.order.cancel.dlq} + 路由键 {@code mall.order.cancel.failed}。消费端重试耗尽后消息落这里，
     * 而不是被静默丢弃或陷入无休止的重复消费。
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
     * 秒杀取消队列的死信三件套：交换机 {@code mall.seckill.dlx} + 队列 {@code mall.seckill.cancel.dlq}
     * + 路由键 {@code mall.seckill.cancel.failed}。消费端重试耗尽后消息落这里，而不是被静默丢弃或陷入无休止的重复消费。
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
