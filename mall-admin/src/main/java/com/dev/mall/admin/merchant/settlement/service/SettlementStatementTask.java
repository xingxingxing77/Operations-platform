package com.dev.mall.admin.merchant.settlement.service;

import com.dev.mall.admin.merchant.settlement.service.MerchantStatementService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * B-MT9-4 月结单定时任务：默认每月 1 日 01:30 生成上月月结单。
 *
 * <p>由 mall.settlement.statement.enabled 单独控制（默认 true），不受结算扫描开关影响；回滚时两个开关一起关。
 */
@Component
@ConditionalOnProperty(name = "mall.settlement.statement.enabled", havingValue = "true", matchIfMissing = true)
public class SettlementStatementTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(SettlementStatementTask.class);

    @Autowired
    private MerchantStatementService statementService;

    @Scheduled(cron = "${mall.settlement.statement.cron:0 30 1 1 * ?}")
    public void generatePreviousMonth() {
        try {
            int count = statementService.generatePreviousMonth().size();
            LOGGER.info("月结单定时生成完成 count={}", count);
        } catch (RuntimeException e) {
            LOGGER.error("月结单定时生成异常 error={}", e.toString(), e);
        }
    }
}
