package com.dev.mall.admin.merchant.settlement.service;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementEngine;
import com.dev.mall.admin.shared.SettlementErrorCode;
import com.dev.mall.admin.merchant.settlement.dao.MerchantSettlementDao;
import com.dev.mall.admin.merchant.settlement.dto.SettlementRunResult;
import com.dev.mall.mapper.OmsSettlementConfigMapper;
import com.dev.mall.model.OmsSettlementConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * B-MT9 结算扫描编排：按两个游标分批取候选、逐条走独立事务引擎、单条失败记日志并跳过，最后写回游标。
 *
 * <p>取满批次则游标推进到本批最大 id，未取满则回绕到 0（下一轮从头捕获售后拒绝/新成功退款等状态变化）；
 * 单条失败不挡后面，坏数据会在回绕后重试。
 */
@Service
public class MerchantSettlementSweepService {

    private static final Logger LOGGER = LoggerFactory.getLogger(MerchantSettlementSweepService.class);
    private static final long CONFIG_ID = 1L;
    private static final int DEFAULT_BATCH = 200;
    private static final int MAX_BATCH = 1000;

    @Autowired
    private MerchantSettlementDao settlementDao;
    @Autowired
    private OmsSettlementConfigMapper configMapper;
    @Autowired
    private MerchantSettlementEngine engine;

    public SettlementRunResult sweep(Integer limitParam) {
        OmsSettlementConfig cfg = configMapper.selectByPrimaryKey(CONFIG_ID);
        if (cfg == null || !Integer.valueOf(1).equals(cfg.getConfigured())) {
            throw new ApiException(SettlementErrorCode.SETTLEMENT_CONFIG_NOT_INITIALIZED);
        }
        int batch = limitParam == null || limitParam <= 0 ? DEFAULT_BATCH : Math.min(limitParam, MAX_BATCH);
        int settled = 0;
        int skipped = 0;
        int reversed = 0;

        long settleCursor = cfg.getSettleCursor() == null ? 0L : cfg.getSettleCursor();
        List<Long> settleIds = settlementDao.selectSettleCandidates(settleCursor, batch);
        for (Long subOrderId : settleIds) {
            try {
                if (engine.settleSubOrder(subOrderId)) {
                    settled++;
                } else {
                    skipped++;
                }
            } catch (RuntimeException e) {
                skipped++;
                LOGGER.error("结算子单失败已跳过 subOrderId={} error={}", subOrderId, e.toString(), e);
            }
        }
        long nextSettleCursor = settleIds.size() == batch ? settleIds.get(settleIds.size() - 1) : 0L;

        long reversalCursor = cfg.getReversalCursor() == null ? 0L : cfg.getReversalCursor();
        List<Long> reversalIds = settlementDao.selectReversalCandidates(reversalCursor, batch);
        for (Long applyId : reversalIds) {
            try {
                if (engine.applyRefundReversal(applyId)) {
                    reversed++;
                } else {
                    skipped++;
                }
            } catch (RuntimeException e) {
                skipped++;
                LOGGER.error("退款冲减失败已跳过 applyId={} error={}", applyId, e.toString(), e);
            }
        }
        long nextReversalCursor = reversalIds.size() == batch ? reversalIds.get(reversalIds.size() - 1) : 0L;

        settlementDao.updateCursors(CONFIG_ID, nextSettleCursor, nextReversalCursor);
        return new SettlementRunResult(settled, skipped, reversed);
    }
}
