package com.dev.mall.portal.config;

import com.dev.mall.portal.domain.QueueEnum;
import org.springframework.amqp.core.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 消息队列相关配置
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
     * 订单延迟队列队列所绑定的交换机
     */
    @Bean
    DirectExchange orderTtlDirect() {
        return (DirectExchange) ExchangeBuilder
                .directExchange(QueueEnum.QUEUE_TTL_ORDER_CANCEL.getExchange())
                .durable(true)
                .build();
    }

    /**
     * 订单实际消费队列。
     * 🔴 `T-18`（2026-10-11 补）：带 {@code x-dead-letter-*} ⇒ 消费端重试耗尽后落 {@code mall.order.cancel.dlq}。
     * ⚠️ **队列参数建后不可改**（D42 / 批64 现证）：在已存在且无这些参数的队列上启动，服务**照样起得来**、
     * 消费端**照样挂得上**，只有 {@code RabbitAdmin} 连续报 {@code PRECONDITION_FAILED}
     * ⇒ 危害是**死信接线静默不存在**，不是起不来。
     * ⇒ 迁移只能「先证 {@code messages=0} → 删旧队列 → 由本声明重建」（本次已按此顺序做并回读验证）。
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
     * 普通订单取消队列的**死信交换机**（`T-18`）。与 {@link #seckillDlx()} 同形、同理由：
     * 没有下一个去处，一条毒消息就会被静默丢弃或热循环。
     */
    @Bean
    DirectExchange orderDlx() {
        return (DirectExchange) ExchangeBuilder
                .directExchange(QueueEnum.QUEUE_ORDER_CANCEL_DLX.getExchange())
                .durable(true)
                .build();
    }

    /**
     * 死信落地的队列 —— 与秒杀那只一样**故意不挂消费者**：一有人消费就等于把死信悄悄清掉，深度再也看不见。
     * 巡检读数 = {@code rabbitmqctl -p /mall list_queues name messages} 里这一行的 messages>0。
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

    @Bean
    DirectExchange seckillDirect() {
        return (DirectExchange) ExchangeBuilder
                .directExchange(QueueEnum.QUEUE_SECKILL_CANCEL.getExchange())
                .durable(true)
                .build();
    }

    @Bean
    DirectExchange seckillTtlDirect() {
        return (DirectExchange) ExchangeBuilder
                .directExchange(QueueEnum.QUEUE_TTL_SECKILL_CANCEL.getExchange())
                .durable(true)
                .build();
    }

    /**
     * 秒杀取消消费队列的**死信交换机**（T-18）。
     * 🔴 它不是装饰：这条队列中过一条毒消息就会被静默丢弃或热循环，因为没有下一个去处。
     * 本仓的种子 SQL 里 {@code mall.seckill.dlx} 一直没有 owner（批7 现证全仓零命中），这份声明就是那个 owner。
     */
    @Bean
    DirectExchange seckillDlx() {
        return (DirectExchange) ExchangeBuilder
                .directExchange(QueueEnum.QUEUE_SECKILL_CANCEL_DLX.getExchange())
                .durable(true)
                .build();
    }

    /**
     * 死信落地的队列 —— 故意**不挂消费者**：一有人消费就等于把死信悄悄清掉，深度再也看不见。
     * 巡检读数是 {@code rabbitmqctl -p /mall list_queues name messages} 里这一行的 messages>0（阈值与命令见 docs/operations/runbook.md）。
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
     * 秒杀取消消费队列。
     * 🔴 带 {@code x-dead-letter-*} 参数，而<b>队列参数建后不可改</b>（D42）。批64 在 dev 云机现证它的失效形态：
     * 在已存在且无这些参数的队列上启动，服务<b>照样启动成功</b>（{@code Started MallPortalApplication in 26.013 s}）、
     * 消费端<b>照样挂上去</b>（{@code mall.seckill.cancel} consumers=1、args 仍是 {@code []}），
     * 只有 {@code RabbitAdmin} 的声明连续报 {@code PRECONDITION_FAILED - inequivalent arg 'x-dead-letter-exchange'}（同一轮 5 次）
     * ——⇒ 危害是<b>死信接线静默不存在</b>，不是起不来；服务看着完全健康，所以比启动失败更容易漏。
     * 更阴的是那一轮排在其后的声明会被跳过：批64 就遇到 {@code dlq} 建出来了而 {@code dlx→dlq} 绑定缺失，
     * 重启让整轮声明跑完（{@code PRECONDITION_FAILED} 计数 0）才补齐。
     * ⇒ 迁移只能「先证 {@code messages=0} → 删旧队列 → 由本声明重建」，顺序与读数见
     * {@code docs/operations/change-ticket-T13-T15-T18.md} §C 第 3 步（dev 云机已按此迁完并验过死信真落地）。
     */
    @Bean
    public Queue seckillCancelQueue() {
        return QueueBuilder
                .durable(QueueEnum.QUEUE_SECKILL_CANCEL.getName())
                .withArgument("x-dead-letter-exchange", QueueEnum.QUEUE_SECKILL_CANCEL_DLX.getExchange())
                .withArgument("x-dead-letter-routing-key", QueueEnum.QUEUE_SECKILL_CANCEL_DLX.getRouteKey())
                .build();
    }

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
