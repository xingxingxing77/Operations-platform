package com.dev.mall.admin.merchant.settlement.dto;

import java.math.BigDecimal;

/** 商家余额与有效费率视图（M9-01 / P9-07）。 */
public class MerchantBalanceView {

    private Long merchantId;
    private BigDecimal availableAmount;
    private BigDecimal frozenAmount;
    private BigDecimal totalSettledAmount;
    private BigDecimal totalReversedAmount;
    private BigDecimal totalWithdrawnAmount;
    private BigDecimal commissionRate;
    private BigDecimal serviceFeeRate;
    private BigDecimal effectiveCommissionRate;
    private BigDecimal effectiveServiceFeeRate;
    private BigDecimal defaultCommissionRate;
    private BigDecimal defaultServiceFeeRate;
    private BigDecimal minWithdrawalAmount;

    public Long getMerchantId() {
        return merchantId;
    }

    public void setMerchantId(Long merchantId) {
        this.merchantId = merchantId;
    }

    public BigDecimal getAvailableAmount() {
        return availableAmount;
    }

    public void setAvailableAmount(BigDecimal availableAmount) {
        this.availableAmount = availableAmount;
    }

    public BigDecimal getFrozenAmount() {
        return frozenAmount;
    }

    public void setFrozenAmount(BigDecimal frozenAmount) {
        this.frozenAmount = frozenAmount;
    }

    public BigDecimal getTotalSettledAmount() {
        return totalSettledAmount;
    }

    public void setTotalSettledAmount(BigDecimal totalSettledAmount) {
        this.totalSettledAmount = totalSettledAmount;
    }

    public BigDecimal getTotalReversedAmount() {
        return totalReversedAmount;
    }

    public void setTotalReversedAmount(BigDecimal totalReversedAmount) {
        this.totalReversedAmount = totalReversedAmount;
    }

    public BigDecimal getTotalWithdrawnAmount() {
        return totalWithdrawnAmount;
    }

    public void setTotalWithdrawnAmount(BigDecimal totalWithdrawnAmount) {
        this.totalWithdrawnAmount = totalWithdrawnAmount;
    }

    public BigDecimal getCommissionRate() {
        return commissionRate;
    }

    public void setCommissionRate(BigDecimal commissionRate) {
        this.commissionRate = commissionRate;
    }

    public BigDecimal getServiceFeeRate() {
        return serviceFeeRate;
    }

    public void setServiceFeeRate(BigDecimal serviceFeeRate) {
        this.serviceFeeRate = serviceFeeRate;
    }

    public BigDecimal getEffectiveCommissionRate() {
        return effectiveCommissionRate;
    }

    public void setEffectiveCommissionRate(BigDecimal effectiveCommissionRate) {
        this.effectiveCommissionRate = effectiveCommissionRate;
    }

    public BigDecimal getEffectiveServiceFeeRate() {
        return effectiveServiceFeeRate;
    }

    public void setEffectiveServiceFeeRate(BigDecimal effectiveServiceFeeRate) {
        this.effectiveServiceFeeRate = effectiveServiceFeeRate;
    }

    public BigDecimal getDefaultCommissionRate() {
        return defaultCommissionRate;
    }

    public void setDefaultCommissionRate(BigDecimal defaultCommissionRate) {
        this.defaultCommissionRate = defaultCommissionRate;
    }

    public BigDecimal getDefaultServiceFeeRate() {
        return defaultServiceFeeRate;
    }

    public void setDefaultServiceFeeRate(BigDecimal defaultServiceFeeRate) {
        this.defaultServiceFeeRate = defaultServiceFeeRate;
    }

    public BigDecimal getMinWithdrawalAmount() {
        return minWithdrawalAmount;
    }

    public void setMinWithdrawalAmount(BigDecimal minWithdrawalAmount) {
        this.minWithdrawalAmount = minWithdrawalAmount;
    }
}
