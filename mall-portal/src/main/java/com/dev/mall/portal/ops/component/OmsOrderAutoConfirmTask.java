package com.dev.mall.portal.ops.component;

import com.dev.mall.portal.order.service.OmsPortalOrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 自动确认收货定时任务（R3）：把超过 {@code oms_order.auto_confirm_day} 仍未确认的已发货订单
 * 推进到已收货（status=3 / confirm_status=1 / receive_time=NOW()）。
 *
 * <p>由 {@code mall.order.auto-confirm.enabled} 开关控制：application.yml 默认 false（fail-safe），
 * dev 置 true。多实例同开安全：逐单 CAS（status=2 + 未软删 + 无在途售后），只有抢到 1 行的实例
 * 会写事实记录。
 */
@Component
@ConditionalOnProperty(name = "mall.order.auto-confirm.enabled", havingValue = "true")
public class OmsOrderAutoConfirmTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(OmsOrderAutoConfirmTask.class);

    @Autowired
    private OmsPortalOrderService portalOrderService;

    /** 单轮最多处理单数（防一次扫描把库拖住）。 */
    @Value("${mall.order.auto-confirm.limit:200}")
    private int limit;

    /** 默认每天 02:30 扫一轮；cron 可配。 */
    @Scheduled(cron = "${mall.order.auto-confirm.cron:0 30 2 * * ?}")
    public void autoConfirmReceive() {
        int count = portalOrderService.autoConfirmReceive(limit);
        LOGGER.info("自动确认收货，本轮推进订单数：{}", count);
    }
}
