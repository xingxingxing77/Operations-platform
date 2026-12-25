package com.dev.mall.admin.merchant.settlement.service;

import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementCalculator.RefundLine;
import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementCalculator.ReversalResult;
import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementCalculator.SettlementResult;
import com.dev.mall.admin.merchant.settlement.dao.MerchantSettlementDao;
import com.dev.mall.mapper.OmsMerchantBalanceLedgerMapper;
import com.dev.mall.mapper.OmsMerchantBalanceMapper;
import com.dev.mall.mapper.OmsMerchantSettlementAdjustMapper;
import com.dev.mall.mapper.OmsMerchantSettlementMapper;
import com.dev.mall.mapper.OmsOrderItemMapper;
import com.dev.mall.mapper.OmsOrderReturnApplyMapper;
import com.dev.mall.mapper.OmsSettlementConfigMapper;
import com.dev.mall.mapper.OmsSubOrderMapper;
import com.dev.mall.mapper.UmsMerchantMapper;
import com.dev.mall.model.OmsMerchantBalance;
import com.dev.mall.model.OmsMerchantBalanceLedger;
import com.dev.mall.model.OmsMerchantSettlement;
import com.dev.mall.model.OmsMerchantSettlementAdjust;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.model.OmsSettlementConfig;
import com.dev.mall.model.OmsSubOrder;
import com.dev.mall.model.UmsMerchant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * B-MT9 结算引擎：一条子单入账、一条成功退款冲减，各自一个事务。
 *
 * <p>锁序统一先锁子单行，再锁该子单售后行/结算行/余额行；唯一键（结算行 sub_order_id、调整行 return_apply_id、
 * 账本 biz_no）兜底幂等。金额口径见 {@link MerchantSettlementCalculator}；数据缺失或金额与明细不一致时抛异常，
 * 由扫描服务记日志跳过，不猜金额、不写半截账。
 */
@Service
public class MerchantSettlementEngine {

    private static final Logger LOGGER = LoggerFactory.getLogger(MerchantSettlementEngine.class);
    private static final long CONFIG_ID = 1L;
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final int STATUS_SETTLED = 1;
    private static final int STATUS_FULLY_REVERSED = 2;
    private static final int STATUS_NOTHING_TO_SETTLE = 3;

    @Autowired
    private MerchantSettlementDao settlementDao;
    @Autowired
    private OmsSubOrderMapper subOrderMapper;
    @Autowired
    private OmsOrderReturnApplyMapper returnApplyMapper;
    @Autowired
    private OmsOrderItemMapper orderItemMapper;
    @Autowired
    private UmsMerchantMapper merchantMapper;
    @Autowired
    private OmsSettlementConfigMapper configMapper;
    @Autowired
    private OmsMerchantSettlementMapper settlementMapper;
    @Autowired
    private OmsMerchantSettlementAdjustMapper adjustMapper;
    @Autowired
    private OmsMerchantBalanceMapper balanceMapper;
    @Autowired
    private OmsMerchantBalanceLedgerMapper ledgerMapper;

    /** 结算一个子单；返回 true=本次写了结算行（含无可结算金额行），false=复查不满足条件/已结算跳过。 */
    @Transactional
    public boolean settleSubOrder(Long subOrderId) {
        if (subOrderId == null) {
            return false;
        }
        subOrderMapper.lockSubOrder(subOrderId);
        OmsSubOrder sub = subOrderMapper.selectByPrimaryKey(subOrderId);
        if (sub == null || !Integer.valueOf(3).equals(sub.getStatus())
                || sub.getMerchantId() == null || sub.getMerchantId() == 0L
                || Integer.valueOf(1).equals(sub.getLegacy())) {
            return false;
        }
        OmsSettlementConfig cfg = configMapper.selectByPrimaryKey(CONFIG_ID);
        if (cfg == null || !Integer.valueOf(1).equals(cfg.getConfigured())) {
            return false;
        }
        if (settlementMapper.selectBySubOrderId(subOrderId) != null) {
            return false;
        }
        List<OmsOrderReturnApply> applies = settlementDao.selectAppliesForUpdate(subOrderId);
        if (applies == null) {
            applies = new ArrayList<>();
        }
        for (OmsOrderReturnApply apply : applies) {
            if (isInProgress(apply)) {
                return false;
            }
        }
        List<OmsOrderReturnApply> preSuccess = new ArrayList<>();
        List<RefundLine> preLines = new ArrayList<>();
        for (OmsOrderReturnApply apply : applies) {
            if (isRefundSuccess(apply)) {
                preSuccess.add(apply);
                preLines.add(buildRefundLine(apply));
            }
        }
        UmsMerchant merchant = merchantMapper.selectByPrimaryKey(sub.getMerchantId());
        if (merchant == null) {
            throw new IllegalStateException("商家不存在 merchantId=" + sub.getMerchantId());
        }
        BigDecimal commissionRate = merchant.getCommissionRate() == null
                ? cfg.getDefaultCommissionRate() : merchant.getCommissionRate();
        BigDecimal serviceFeeRate = merchant.getServiceFeeRate() == null
                ? cfg.getDefaultServiceFeeRate() : merchant.getServiceFeeRate();
        SettlementResult result;
        try {
            result = MerchantSettlementCalculator.settle(sub.getTotalAmount(), sub.getPromotionAmount(),
                    sub.getFreightAmount(), preLines, commissionRate, serviceFeeRate);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("子单 " + subOrderId + " 结算数据不一致：" + e.getMessage(), e);
        }
        Date now = settlementDao.selectDbNow();
        boolean nothingToSettle = result.remainingGross().signum() == 0;
        OmsMerchantSettlement settlement = new OmsMerchantSettlement();
        settlement.setSubOrderId(subOrderId);
        settlement.setParentOrderId(sub.getParentOrderId());
        settlement.setMerchantId(sub.getMerchantId());
        settlement.setMerchantGrossAmount(result.remainingGross());
        settlement.setGoodsBaseAmount(result.remainingGoodsBase());
        settlement.setCommissionRate(nvlRate(commissionRate));
        settlement.setCommissionAmount(result.commission());
        settlement.setServiceFeeRate(nvlRate(serviceFeeRate));
        settlement.setServiceFeeAmount(result.serviceFee());
        settlement.setSettledAmount(result.settledNet());
        settlement.setReversedGrossAmount(ZERO);
        settlement.setReversedCommissionAmount(ZERO);
        settlement.setReversedServiceFeeAmount(ZERO);
        settlement.setReversedNetAmount(ZERO);
        settlement.setStatus(nothingToSettle ? STATUS_NOTHING_TO_SETTLE : STATUS_SETTLED);
        settlement.setSettledAt(now);
        settlement.setCreateTime(now);
        settlement.setUpdateTime(now);
        settlementMapper.insert(settlement);
        for (int i = 0; i < preSuccess.size(); i++) {
            insertPreSettleAdjust(settlement.getId(), sub, preSuccess.get(i), preLines.get(i), now);
        }
        if (!nothingToSettle) {
            applyBalanceChange(sub.getMerchantId(), result.settledNet(), ZERO, result.settledNet(), ZERO, ZERO,
                    "SETTLE", "SETTLE:" + subOrderId, subOrderId, null, null,
                    result.remainingGross(), result.commission(), result.serviceFee(), now, "子单结算入账");
        }
        return true;
    }

    /** 冲减一笔结算后成功的退款；返回 true=本次写了冲减行/账本，false=复查不满足或已处理跳过。 */
    @Transactional
    public boolean applyRefundReversal(Long applyId) {
        if (applyId == null) {
            return false;
        }
        OmsOrderReturnApply probe = returnApplyMapper.selectByPrimaryKey(applyId);
        if (probe == null || !isRefundSuccess(probe) || probe.getSubOrderId() == null) {
            return false;
        }
        Long subOrderId = probe.getSubOrderId();
        subOrderMapper.lockSubOrder(subOrderId);
        OmsOrderReturnApply apply = returnApplyMapper.selectByPrimaryKey(applyId);
        if (apply == null || !isRefundSuccess(apply)) {
            return false;
        }
        OmsMerchantSettlement settlement = settlementDao.selectSettlementForUpdate(subOrderId);
        if (settlement == null) {
            return false;
        }
        if (adjustMapper.selectByReturnApplyId(applyId) != null) {
            return false;
        }
        RefundLine line = buildRefundLine(apply);
        BigDecimal cumulativeGoods = nvl(settlementDao.sumPostSettleReversedGoodsBase(settlement.getId()))
                .add(line.goodsBaseAmount());
        ReversalResult reversal;
        try {
            reversal = MerchantSettlementCalculator.reverse(settlement.getCommissionAmount(),
                    settlement.getServiceFeeAmount(), settlement.getReversedCommissionAmount(),
                    settlement.getReversedServiceFeeAmount(), cumulativeGoods, settlement.getCommissionRate(),
                    settlement.getServiceFeeRate(), line.grossAmount());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("退款冲减数据不一致 applyId=" + applyId + "：" + e.getMessage(), e);
        }
        Date now = settlementDao.selectDbNow();
        OmsMerchantSettlementAdjust adjust = new OmsMerchantSettlementAdjust();
        adjust.setSettlementId(settlement.getId());
        adjust.setSubOrderId(subOrderId);
        adjust.setMerchantId(settlement.getMerchantId());
        adjust.setReturnApplyId(applyId);
        adjust.setPhase("POST_SETTLE");
        adjust.setRefundedBuyerAmount(nvl(apply.getReturnAmount()));
        adjust.setReversedPlatformSubsidy(line.reversedSubsidy());
        adjust.setReversedFreightAmount(line.reversedFreightAmount());
        adjust.setReversedGrossAmount(line.grossAmount());
        adjust.setReversedGoodsBaseAmount(line.goodsBaseAmount());
        adjust.setReversedCommissionAmount(reversal.deltaCommission());
        adjust.setReversedServiceFeeAmount(reversal.deltaServiceFee());
        adjust.setNetReversalAmount(reversal.netReversal());
        adjust.setCreateTime(now);
        adjustMapper.insert(adjust);

        BigDecimal newReversedGross = nvl(settlement.getReversedGrossAmount()).add(line.grossAmount());
        BigDecimal newReversedCommission = nvl(settlement.getReversedCommissionAmount()).add(reversal.deltaCommission());
        BigDecimal newReversedServiceFee = nvl(settlement.getReversedServiceFeeAmount()).add(reversal.deltaServiceFee());
        BigDecimal newReversedNet = nvl(settlement.getReversedNetAmount()).add(reversal.netReversal());
        int status = settlement.getStatus() == null ? STATUS_SETTLED : settlement.getStatus();
        if (settlement.getSettledAmount() != null && settlement.getSettledAmount().signum() > 0
                && newReversedNet.compareTo(settlement.getSettledAmount()) >= 0) {
            status = STATUS_FULLY_REVERSED;
        }
        settlementDao.updateSettlementReversal(settlement.getId(), newReversedGross, newReversedCommission,
                newReversedServiceFee, newReversedNet, status, now);
        applyBalanceChange(settlement.getMerchantId(), reversal.netReversal().negate(), ZERO, ZERO,
                reversal.netReversal(), ZERO, "REFUND_REVERSAL", "REFUND:" + applyId, subOrderId, applyId, null,
                line.grossAmount(), reversal.deltaCommission(), reversal.deltaServiceFee(), now, "售后退款冲减");
        return true;
    }

    private void insertPreSettleAdjust(Long settlementId, OmsSubOrder sub, OmsOrderReturnApply apply,
                                       RefundLine line, Date now) {
        OmsMerchantSettlementAdjust adjust = new OmsMerchantSettlementAdjust();
        adjust.setSettlementId(settlementId);
        adjust.setSubOrderId(sub.getId());
        adjust.setMerchantId(sub.getMerchantId());
        adjust.setReturnApplyId(apply.getId());
        adjust.setPhase("PRE_SETTLE");
        adjust.setRefundedBuyerAmount(nvl(apply.getReturnAmount()));
        adjust.setReversedPlatformSubsidy(line.reversedSubsidy());
        adjust.setReversedFreightAmount(line.reversedFreightAmount());
        adjust.setReversedGrossAmount(line.grossAmount());
        adjust.setReversedGoodsBaseAmount(line.goodsBaseAmount());
        adjust.setReversedCommissionAmount(ZERO);
        adjust.setReversedServiceFeeAmount(ZERO);
        adjust.setNetReversalAmount(ZERO);
        adjust.setCreateTime(now);
        adjustMapper.insert(adjust);
    }

    /** 从一条售后单与订单明细算结算口径分解，并校验 gross = goodsBase + freight。 */
    private RefundLine buildRefundLine(OmsOrderReturnApply apply) {
        if (apply.getOrderItemId() == null) {
            throw new IllegalStateException("售后缺少订单明细 id applyId=" + apply.getId());
        }
        OmsOrderItem item = orderItemMapper.selectByPrimaryKey(apply.getOrderItemId());
        if (item == null) {
            throw new IllegalStateException("订单明细不存在 applyId=" + apply.getId()
                    + " orderItemId=" + apply.getOrderItemId());
        }
        int qty = apply.getReturnQuantity() == null ? 1 : apply.getReturnQuantity();
        BigDecimal q = BigDecimal.valueOf(qty);
        BigDecimal subsidy = q.multiply(nvl(item.getCouponAmount()).add(nvl(item.getIntegrationAmount())));
        BigDecimal goodsBase = q.multiply(nvl(item.getProductPrice()).subtract(nvl(item.getPromotionAmount())));
        BigDecimal buyer = nvl(apply.getReturnAmount());
        BigDecimal freight = nvl(apply.getFreightRefundAmount());
        BigDecimal gross = buyer.add(subsidy);
        if (gross.compareTo(goodsBase.add(freight)) != 0) {
            throw new IllegalStateException("退款金额与明细不一致 applyId=" + apply.getId()
                    + " gross=" + gross + " goodsBase=" + goodsBase + " freight=" + freight);
        }
        return new RefundLine(buyer, subsidy, freight, goodsBase);
    }

    private void applyBalanceChange(Long merchantId, BigDecimal availableDelta, BigDecimal frozenDelta,
                                    BigDecimal totalSettledDelta, BigDecimal totalReversedDelta,
                                    BigDecimal totalWithdrawnDelta, String entryType, String bizNo,
                                    Long subOrderId, Long returnApplyId, Long withdrawalId,
                                    BigDecimal grossAmount, BigDecimal commissionAmount, BigDecimal serviceFeeAmount,
                                    Date now, String remark) {
        OmsMerchantBalance balance = settlementDao.selectBalanceForUpdate(merchantId);
        if (balance == null) {
            settlementDao.insertBalanceIfAbsent(merchantId, now);
            balance = settlementDao.selectBalanceForUpdate(merchantId);
        }
        if (balance == null) {
            throw new IllegalStateException("商家余额行建立失败 merchantId=" + merchantId);
        }
        BigDecimal availableAfter = nvl(balance.getAvailableAmount()).add(nvl(availableDelta));
        BigDecimal frozenAfter = nvl(balance.getFrozenAmount()).add(nvl(frozenDelta));
        balance.setAvailableAmount(availableAfter);
        balance.setFrozenAmount(frozenAfter);
        balance.setTotalSettledAmount(nvl(balance.getTotalSettledAmount()).add(nvl(totalSettledDelta)));
        balance.setTotalReversedAmount(nvl(balance.getTotalReversedAmount()).add(nvl(totalReversedDelta)));
        balance.setTotalWithdrawnAmount(nvl(balance.getTotalWithdrawnAmount()).add(nvl(totalWithdrawnDelta)));
        balance.setUpdateTime(now);
        balanceMapper.updateByPrimaryKey(balance);

        OmsMerchantBalanceLedger ledger = new OmsMerchantBalanceLedger();
        ledger.setMerchantId(merchantId);
        ledger.setEntryType(entryType);
        ledger.setBizNo(bizNo);
        ledger.setSubOrderId(subOrderId);
        ledger.setReturnApplyId(returnApplyId);
        ledger.setWithdrawalId(withdrawalId);
        ledger.setAmount(availableDelta);
        ledger.setFrozenChange(frozenDelta);
        ledger.setAvailableAfter(availableAfter);
        ledger.setFrozenAfter(frozenAfter);
        ledger.setGrossAmount(grossAmount);
        ledger.setCommissionAmount(commissionAmount);
        ledger.setServiceFeeAmount(serviceFeeAmount);
        ledger.setRemark(remark);
        ledger.setCreateTime(now);
        ledgerMapper.insert(ledger);
        LOGGER.info("余额变动 merchantId={} type={} bizNo={} amount={} availableAfter={}",
                merchantId, entryType, bizNo, availableDelta, availableAfter);
    }

    private static boolean isInProgress(OmsOrderReturnApply apply) {
        Integer status = apply.getStatus();
        if (Integer.valueOf(0).equals(status) || Integer.valueOf(1).equals(status)) {
            return true;
        }
        return Integer.valueOf(2).equals(status) && !Integer.valueOf(1).equals(apply.getRefundStatus());
    }

    private static boolean isRefundSuccess(OmsOrderReturnApply apply) {
        return Integer.valueOf(1).equals(apply.getRefundStatus());
    }

    private static BigDecimal nvlRate(BigDecimal rate) {
        return rate == null ? new BigDecimal("0.0000") : rate;
    }

    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? ZERO : value;
    }
}
