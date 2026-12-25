package com.dev.mall.admin.merchant.settlement.service;

import com.dev.mall.admin.shared.SettlementErrorCode;

import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementSweepService;
import com.dev.mall.admin.merchant.settlement.dto.SettlementRunResult;
import com.dev.mall.common.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * B-MT9 结算定时扫描：默认 60 秒一轮（initialDelay 15s），仅 mall.settlement.sweep.enabled=true 时装配。
 *
 * <p>全局费率未显式配置（configured=0）由扫描服务抛固定码，这里只记 debug 跳过，不重复刷错误日志。
 */
@Component
@ConditionalOnProperty(name = "mall.settlement.sweep.enabled", havingValue = "true")
public class SettlementSweepTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(SettlementSweepTask.class);

    @Autowired
    private MerchantSettlementSweepService sweepService;

    @Scheduled(fixedDelayString = "${mall.settlement.sweep.interval-ms:60000}",
            initialDelayString = "${mall.settlement.sweep.initial-delay-ms:15000}")
    public void sweep() {
        try {
            SettlementRunResult result = sweepService.sweep(null);
            if (result.getSettledCount() > 0 || result.getReversedCount() > 0 || result.getSkippedCount() > 0) {
                LOGGER.info("结算扫描完成 settled={} reversed={} skipped={}", result.getSettledCount(),
                        result.getReversedCount(), result.getSkippedCount());
            }
        } catch (ApiException e) {
            if (e.getErrorCode() == SettlementErrorCode.SETTLEMENT_CONFIG_NOT_INITIALIZED) {
                LOGGER.debug("结算扫描跳过：全局费率尚未显式配置（configured=0）");
            } else {
                LOGGER.warn("结算扫描业务失败 error={}", e.getMessage());
            }
        } catch (RuntimeException e) {
            LOGGER.error("结算扫描异常 error={}", e.toString(), e);
        }
    }
}
