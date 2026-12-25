package com.dev.mall.admin.merchant.settlement.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * B-MT9 结算计算器（纯函数）：按 B-MT0《结算输入说明》的口径算子单入账与退款冲减金额。
 *
 * <p>计佣基数 = 子单商品额 − 促销（不含运费）；费用率各自 HALF_UP 到分，服务费封顶到「基数 − 佣金」；
 * 退款冲减按累计商品基数算目标额与已冲值取差额，delta 设 0 下限与本次 gross 上限，冲减净额恒 ≥ 0。
 */
public final class MerchantSettlementCalculator {

    private static final BigDecimal ZERO = new BigDecimal("0.00");

    private MerchantSettlementCalculator() {
    }

    /** 一条已退款成功的售后申请在结算口径下的分解。 */
    public record RefundLine(BigDecimal refundedBuyerAmount, BigDecimal reversedSubsidy,
                             BigDecimal reversedFreightAmount, BigDecimal goodsBaseAmount) {
        /** 商家应得冲减额 = 买家退款现金 + 平台补贴冲回（含运费时自然含运费）。 */
        public BigDecimal grossAmount() {
            return money(nvl(refundedBuyerAmount).add(nvl(reversedSubsidy)));
        }
    }

    /** 子单结算结果；remainingGross=0 时由调用方记为无可结算金额（status=3）。 */
    public record SettlementResult(BigDecimal remainingGross, BigDecimal remainingGoodsBase,
                                   BigDecimal commission, BigDecimal serviceFee, BigDecimal settledNet) {
    }

    /** 单笔结算后退款冲减结果。 */
    public record ReversalResult(BigDecimal deltaCommission, BigDecimal deltaServiceFee, BigDecimal netReversal) {
    }

    /**
     * 结算计算：total/promotion/freight 来自子单六项，preRefunds 为结算前已成功退款；
     * remainingGross 或 remainingGoodsBase 为负视为脏数据抛异常，由引擎跳过并记错误日志。
     */
    public static SettlementResult settle(BigDecimal totalAmount, BigDecimal promotionAmount, BigDecimal freightAmount,
                                          List<RefundLine> preRefunds, BigDecimal commissionRate,
                                          BigDecimal serviceFeeRate) {
        BigDecimal merchantGross = money(nvl(totalAmount).subtract(nvl(promotionAmount)).add(nvl(freightAmount)));
        BigDecimal goodsBase = money(nvl(totalAmount).subtract(nvl(promotionAmount)));
        BigDecimal refundedGross = ZERO;
        BigDecimal refundedGoods = ZERO;
        if (preRefunds != null) {
            for (RefundLine line : preRefunds) {
                if (line == null) {
                    continue;
                }
                refundedGross = refundedGross.add(line.grossAmount());
                refundedGoods = refundedGoods.add(nvl(line.goodsBaseAmount()));
            }
        }
        BigDecimal remainingGross = money(merchantGross.subtract(refundedGross));
        BigDecimal remainingGoods = money(goodsBase.subtract(refundedGoods));
        if (remainingGross.signum() < 0 || remainingGoods.signum() < 0) {
            throw new IllegalArgumentException("子单结算余额为负：remainingGross=" + remainingGross
                    + ", remainingGoodsBase=" + remainingGoods);
        }
        BigDecimal commission = round(nvl(commissionRate).multiply(remainingGoods));
        if (commission.signum() < 0) {
            commission = ZERO;
        }
        commission = commission.min(remainingGoods);
        BigDecimal feeRoom = remainingGoods.subtract(commission).max(ZERO);
        BigDecimal serviceFee = round(nvl(serviceFeeRate).multiply(remainingGoods)).max(ZERO).min(feeRoom);
        BigDecimal settledNet = money(remainingGross.subtract(commission).subtract(serviceFee));
        return new SettlementResult(remainingGross, remainingGoods, commission, serviceFee, settledNet);
    }

    /**
     * 结算后退款冲减：cumulativeReversedGoodsBase 含本次退款商品基数（累计 POST_SETTLE + 本次）。
     */
    public static ReversalResult reverse(BigDecimal commissionAmount, BigDecimal serviceFeeAmount,
                                         BigDecimal reversedCommissionSoFar, BigDecimal reversedServiceFeeSoFar,
                                         BigDecimal cumulativeReversedGoodsBase, BigDecimal commissionRate,
                                         BigDecimal serviceFeeRate, BigDecimal grossReversal) {
        if (grossReversal == null || grossReversal.signum() < 0) {
            throw new IllegalArgumentException("冲减基数非法：" + grossReversal);
        }
        BigDecimal targetCommission = round(nvl(commissionRate).multiply(nvl(cumulativeReversedGoodsBase)))
                .min(nvl(commissionAmount).max(ZERO)).max(ZERO);
        BigDecimal targetServiceFee = round(nvl(serviceFeeRate).multiply(nvl(cumulativeReversedGoodsBase)))
                .min(nvl(serviceFeeAmount).max(ZERO)).max(ZERO);
        BigDecimal deltaCommission = targetCommission.subtract(nvl(reversedCommissionSoFar))
                .max(ZERO).min(grossReversal);
        BigDecimal feeRoom = grossReversal.subtract(deltaCommission).max(ZERO);
        BigDecimal deltaServiceFee = targetServiceFee.subtract(nvl(reversedServiceFeeSoFar))
                .max(ZERO).min(feeRoom);
        BigDecimal netReversal = money(grossReversal.subtract(deltaCommission).subtract(deltaServiceFee));
        return new ReversalResult(money(deltaCommission), money(deltaServiceFee), netReversal);
    }

    private static BigDecimal round(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? ZERO : value;
    }
}
