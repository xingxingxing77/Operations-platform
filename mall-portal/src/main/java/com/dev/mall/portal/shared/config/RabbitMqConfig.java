package com.dev.mall.portal.shared.config;

import com.dev.mall.portal.shared.constant.QueueEnum;
import org.springframework.amqp.core.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 消息队列拓扑声明：订单与秒杀两条"延迟取消"链路，结构同构。
 *
 * <p>每条链路都是：业务消息先发到 TTL 队列，到期后经死信参数（{@code x-dead-letter-*}）
 * 转入实际消费队列；实际消费队列同样带死信参数，消费端重试耗尽的消息落到独立的
 * 死信队列留存排查（死信队列故意不挂消费者，积压深度才能被看到）。
 * 注意队列参数创建后不可修改：若环境里已存在同名但参数不一致的旧队列，
 * 声明会持续报 PRECONDITION_FAILED，服务仍能启动但死信接线实际不生效。
 */
@Configuration
public class RabbitMqConfig {

    /**
     * 订单消息实际消费队列所绑定的交换机
     */
    @Bean
    DirectExchange orderDirect() {
        return (DirectExchange) ExchangeBuilder
                .directExchange(QueueEnum.QUEUE_ORDER_CANCEL.getExchange())
                .durable(true)
                .build();
    }

    /**
     * 订单延迟队列所绑定的交换机
     */
    @Bean
    DirectExchange orderTtlDirect() {
        return (DirectExchange) ExchangeBuilder
                .directExchange(QueueEnum.QUEUE_TTL_ORDER_CANCEL.getExchange())
                .durable(true)
                .build();
    }

    /**
     * 订单实际消费队列。带 {@code x-dead-letter-*} 参数：消费端重试耗尽后进入死信队列 {@code mall.order.cancel.dlq}。
     * 注意队列参数创建后不可修改：若环境里已存在同名但无这些参数的旧队列，服务照常启动、消费者照常挂上，
     * 只有 {@code RabbitAdmin} 的声明连续报 {@code PRECONDITION_FAILED} —— 危害是死信接线静默失效，不是起不来。
     * 迁移这类队列只能：先确认 {@code messages=0}，删除旧队列，再由这里的声明重建。
     */
    @Bean
    public Queue orderQueue() {
        return QueueBuilder
                .durable(QueueEnum.QUEUE_ORDER_CANCEL.getName())
                .withArgument("x-dead-letter-exchange", QueueEnum.QUEUE_ORDER_CANCEL_DLX.getExchange())
                .withArgument("x-dead-letter-routing-key", QueueEnum.QUEUE_ORDER_CANCEL_DLX.getRouteKey())
                .build();
    }

    /**
     * 订单取消消费队列的死信交换机。与 {@link #seckillDlx()} 同形、同理由：
     * 重试耗尽的消息必须有下一个去处，否则会被静默丢弃或在队列里反复重投。
     */
    @Bean
    DirectExchange orderDlx() {
        return (DirectExchange) ExchangeBuilder
                .directExchange(QueueEnum.QUEUE_ORDER_CANCEL_DLX.getExchange())
                .durable(true)
                .build();
    }

    /**
     * 订单死信落地队列 —— 与秒杀那只一样故意不挂消费者：一有人消费就等于把死信悄悄清掉，积压深度再也看不见。
     * 排查时看 {@code rabbitmqctl -p /mall list_queues name messages} 输出里这一行的 messages 是否大于 0。
     */
    @Bean
    public Queue orderCancelDlq() {
        return QueueBuilder
                .durable(QueueEnum.QUEUE_ORDER_CANCEL_DLX.getName())
                .build();
    }

    @Bean
    Binding orderCancelDlqBinding(DirectExchange orderDlx, Queue orderCancelDlq) {
        return BindingBuilder
                .bind(orderCancelDlq)
                .to(orderDlx)
                .with(QueueEnum.QUEUE_ORDER_CANCEL_DLX.getRouteKey());
    }

    /**
     * 订单延迟队列（死信队列）
     */
    @Bean
    public Queue orderTtlQueue() {
        return QueueBuilder
                .durable(QueueEnum.QUEUE_TTL_ORDER_CANCEL.getName())
                .withArgument("x-dead-letter-exchange", QueueEnum.QUEUE_ORDER_CANCEL.getExchange())//到期后转发的交换机
                .withArgument("x-dead-letter-routing-key", QueueEnum.QUEUE_ORDER_CANCEL.getRouteKey())//到期后转发的路由键
                .build();
    }

    /**
     * 将订单队列绑定到交换机
     */
    @Bean
    Binding orderBinding(DirectExchange orderDirect,Queue orderQueue){
        return BindingBuilder
                .bind(orderQueue)
                .to(orderDirect)
                .with(QueueEnum.QUEUE_ORDER_CANCEL.getRouteKey());
    }

    /**
     * 将订单延迟队列绑定到交换机
     */
    @Bean
    Binding orderTtlBinding(DirectExchange orderTtlDirect,Queue orderTtlQueue){
        return BindingBuilder
                .bind(orderTtlQueue)
                .to(orderTtlDirect)
                .with(QueueEnum.QUEUE_TTL_ORDER_CANCEL.getRouteKey());
    }

    /** 秒杀取消消费队列绑定的交换机。 */
    @Bean
    DirectExchange seckillDirect() {
        return (DirectExchange) ExchangeBuilder
                .directExchange(QueueEnum.QUEUE_SECKILL_CANCEL.getExchange())
                .durable(true)
                .build();
    }

    /** 秒杀取消延迟队列绑定的交换机。 */
    @Bean
    DirectExchange seckillTtlDirect() {
        return (DirectExchange) ExchangeBuilder
                .directExchange(QueueEnum.QUEUE_TTL_SECKILL_CANCEL.getExchange())
                .durable(true)
                .build();
    }

    /**
     * 秒杀取消消费队列的死信交换机。
     * 它不是装饰：重试耗尽的消息没有下一个去处的话，会被静默丢弃或在队列里反复重投。
     * 种子 SQL 里从未声明过 {@code mall.seckill.dlx}，这里的 Bean 声明就是它的唯一来源。
     */
    @Bean
    DirectExchange seckillDlx() {
        return (DirectExchange) ExchangeBuilder
                .directExchange(QueueEnum.QUEUE_SECKILL_CANCEL_DLX.getExchange())
                .durable(true)
                .build();
    }

    /**
     * 秒杀死信落地队列 —— 故意不挂消费者：一有人消费就等于把死信悄悄清掉，积压深度再也看不见。
     * 排查时看 {@code rabbitmqctl -p /mall list_queues name messages} 输出里这一行的 messages 是否大于 0。
     */
    @Bean
    public Queue seckillCancelDlq() {
        return QueueBuilder
                .durable(QueueEnum.QUEUE_SECKILL_CANCEL_DLX.getName())
                .build();
    }

    @Bean
    Binding seckillCancelDlqBinding(DirectExchange seckillDlx, Queue seckillCancelDlq) {
        return BindingBuilder
                .bind(seckillCancelDlq)
                .to(seckillDlx)
                .with(QueueEnum.QUEUE_SECKILL_CANCEL_DLX.getRouteKey());
    }

    /**
     * 秒杀取消消费队列。带 {@code x-dead-letter-*} 参数，而队列参数创建后不可修改。
     * 若环境里已存在同名但无这些参数的旧队列，失效形态很隐蔽：服务照常启动成功、
     * 消费者照常挂上（{@code mall.seckill.cancel} 的声明参数仍是 {@code []}），
     * 只有 {@code RabbitAdmin} 的声明连续报 {@code PRECONDITION_FAILED - inequivalent arg 'x-dead-letter-exchange'}
     * —— 危害是死信接线静默不存在，不是起不来；服务看着完全健康，比启动失败更容易漏。
     * 且一轮里某条声明失败会中断其后未执行的声明（可能出现死信队列建出来而死信绑定缺失），
     * 重启让整轮声明跑完才补齐。
     * 迁移这类队列只能：先确认 {@code messages=0}，删除旧队列，再由这里的声明重建。
     */
    @Bean
    public Queue seckillCancelQueue() {
        return QueueBuilder
                .durable(QueueEnum.QUEUE_SECKILL_CANCEL.getName())
                .withArgument("x-dead-letter-exchange", QueueEnum.QUEUE_SECKILL_CANCEL_DLX.getExchange())
                .withArgument("x-dead-letter-routing-key", QueueEnum.QUEUE_SECKILL_CANCEL_DLX.getRouteKey())
                .build();
    }

    /**
     * 秒杀取消延迟队列：消息在 TTL 到期后经死信参数转发到秒杀取消消费队列，实现延迟取消。
     */
    @Bean
    public Queue seckillCancelTtlQueue() {
        return QueueBuilder
                .durable(QueueEnum.QUEUE_TTL_SECKILL_CANCEL.getName())
                .withArgument("x-dead-letter-exchange", QueueEnum.QUEUE_SECKILL_CANCEL.getExchange())
                .withArgument("x-dead-letter-routing-key", QueueEnum.QUEUE_SECKILL_CANCEL.getRouteKey())
                .build();
    }

    @Bean
    Binding seckillCancelBinding(DirectExchange seckillDirect, Queue seckillCancelQueue) {
        return BindingBuilder
                .bind(seckillCancelQueue)
                .to(seckillDirect)
                .with(QueueEnum.QUEUE_SECKILL_CANCEL.getRouteKey());
    }

    @Bean
    Binding seckillCancelTtlBinding(DirectExchange seckillTtlDirect, Queue seckillCancelTtlQueue) {
        return BindingBuilder
                .bind(seckillCancelTtlQueue)
                .to(seckillTtlDirect)
                .with(QueueEnum.QUEUE_TTL_SECKILL_CANCEL.getRouteKey());
    }

}
