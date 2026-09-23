package com.dev.mall.portal.component;

import com.dev.mall.portal.service.OmsPortalOrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 订单超时取消并解锁库存的定时器：普通订单那条链路的兜底。
 *
 * <p>正常路径是下单事务提交后投的延时消息（{@code CancelOrderSender} → {@code CancelOrderReceiver}），
 * 但本仓的取消队列<b>没有 DLX</b>（已移交运维的 {@code T-18}），消息丢了没人补 ⇒ 这把兜底必须在场，
 * 否则待付款订单会一直占着 {@code pms_sku_stock.lock_stock}。
 *
 * <p>🔴 秒杀单（{@code oms_order.order_type = 1}）<b>不在扫描范围内</b>，那条路归
 * {@code SeckillPreheatTask.sweepUnpaidExpired}：它除了改订单状态还要回补 Redis 余量并把
 * {@code oms_seckill_purchase} 标 {@code cancelled}。让这把十分钟的扫描去抢秒杀单，会留下
 * 「订单已关闭但 Redis 余量与限购额度都不退」的半截账，比不扫更难收拾。
 *
 * <p>门控 {@code mall.order.timeout-cancel.enabled}：{@code application.yml} 基线 false、
 * dev/prod 各自置 true（IT 用 {@code @ActiveProfiles("it")} ⇒ 拿到的是 false 的基线，
 * 不会有第三条路径在断言中途去扫全站）。多实例同开是安全的：逐单 {@code status 0→4} 条件更新，
 * 只有拿到 1 行的那个实例会释放库存。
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
