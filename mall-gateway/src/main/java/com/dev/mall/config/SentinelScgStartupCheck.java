package com.dev.mall.config;

import com.alibaba.csp.sentinel.adapter.gateway.common.rule.GatewayRuleManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 在启动期打印「网关路由级限流规则到底装了几条」。
 *
 * <p>背景：限流规则没装上时全程静默 —— 拦截不发生、指标里没有对应 routeId 条目、日志里没有任何异常，
 * 只能靠人肉比对两个进程的日志才查得出来。这一行让该状态在启动日志里可直接 grep：
 * 规则为 0 条时输出 {@code WARN}（附排查指引）；非 0 时输出 {@code INFO} 并带规则内容。
 * 规则数据源投递有秒级延迟，因此最多等 {@link #MAX_WAIT_MS} 毫秒再下结论，避免假警报。
 */
@Component
public class SentinelScgStartupCheck {

    private static final Logger LOGGER = LoggerFactory.getLogger(SentinelScgStartupCheck.class);
    private static final int MAX_WAIT_MS = 30_000;
    private static final int STEP_MS = 2_000;

    /** 应用就绪后另起守护线程轮询规则数量，不阻塞启动主线程。 */
    @EventListener(ApplicationReadyEvent.class)
    public void check() {
        Thread t = new Thread(this::pollAndLog, "sentinel-scg-startup-check");
        t.setDaemon(true);
        t.start();
    }

    /** 每 {@link #STEP_MS} 毫秒查一次规则数，直到非 0 或超过 {@link #MAX_WAIT_MS}，再按结果输出 INFO/WARN。 */
    private void pollAndLog() {
        int waited = 0;
        while (ruleCount() == 0 && waited < MAX_WAIT_MS) {
            try {
                Thread.sleep(STEP_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            waited += STEP_MS;
        }
        int n = ruleCount();
        if (n == 0) {
            LOGGER.warn("[sentinel-scg] 启动 {}s 后网关路由级限流规则仍为 0 条 —— 检查 Nacos dataId "
                    + "mall-gateway-flow-rules.json 与 spring.cloud.sentinel.datasource.flow 配置；"
                    + "**当前路由级拦截不生效**（portal MVC 侧不受影响）", MAX_WAIT_MS / 1000);
        } else {
            LOGGER.info("[sentinel-scg] 网关路由级限流规则 {} 条：{}", n, GatewayRuleManager.getRules());
        }
    }

    private static int ruleCount() {
        return GatewayRuleManager.getRules() == null ? 0 : GatewayRuleManager.getRules().size();
    }
}
