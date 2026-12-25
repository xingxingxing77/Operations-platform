package com.dev.mall.portal.ops.component;

import com.dev.mall.portal.order.service.OmsPortalOrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 订单超时取消并解锁库存的定时器：普通订单链路的兜底手段。
 *
 * <p>正常路径是下单事务提交后投出的延时消息（{@code CancelOrderSender} → {@code CancelOrderReceiver}），
 * 但取消队列<b>没有配置死信队列（DLX）</b>，消息丢失后没有补偿手段，所以这个兜底必须在场，
 * 否则待付款订单会一直占着 {@code pms_sku_stock.lock_stock}。
 *
 * <p>秒杀单（{@code oms_order.order_type = 1}）<b>不在扫描范围内</b>，那条路由
 * {@code SeckillPreheatTask.sweepUnpaidExpired} 处理：它除了改订单状态，还要回补 Redis 余量并把
 * {@code oms_seckill_purchase} 标为 {@code cancelled}。若让这个十分钟扫描去处理秒杀单，会留下
 * 「订单已关闭但 Redis 余量与限购额度都未释放」的半途状态，比不扫更难收拾。
 *
 * <p>由 {@code mall.order.timeout-cancel.enabled} 开关控制：{@code application.yml} 中默认 false、
 * dev/prod 各自置 true（集成测试用 {@code @ActiveProfiles("it")} 时取到的是默认 false，
 * 测试断言期间不会有这条路径去扫描全站订单）。多实例同开是安全的：逐单做 {@code status 0→4}
 * 条件更新，只有更新到 1 行的那个实例会释放库存。
 */
@Component
@ConditionalOnProperty(name = "mall.order.timeout-cancel.enabled", havingValue = "true")
public class OrderTimeOutCancelTask {
    private Logger LOGGER = LoggerFactory.getLogger(OrderTimeOutCancelTask.class);
    @Autowired
    private OmsPortalOrderService portalOrderService;

    /**
     * cron表达式：Seconds Minutes Hours DayofMonth Month DayofWeek [Year]
     * 默认每10分钟扫描一次，扫描设定超时时间之前下的订单，如果没支付则取消该订单
     */
    @Scheduled(cron = "${mall.order.timeout-cancel.cron:0 0/10 * ? * ?}")
    public void cancelTimeOutOrder() {
        Integer count = portalOrderService.cancelTimeOutOrder();
        LOGGER.info("取消订单，并根据sku编号释放锁定库存，取消订单数量：{}", count);
    }
}
