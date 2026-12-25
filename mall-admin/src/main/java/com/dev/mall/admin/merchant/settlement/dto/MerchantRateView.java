package com.dev.mall.admin.merchant.settlement.dto;

import java.math.BigDecimal;

/** 单商家有效费率与覆盖值视图（P9-03/P9-04）。 */
public class MerchantRateView {

    private Long merchantId;

    private BigDecimal commissionRate;

    private BigDecimal serviceFeeRate;

    private BigDecimal effectiveCommissionRate;

    private BigDecimal effectiveServiceFeeRate;

    private BigDecimal defaultCommissionRate;

    private BigDecimal defaultServiceFeeRate;

    public Long getMerchantId() {
        return merchantId;
    }

    public void setMerchantId(Long merchantId) {
        this.merchantId = merchantId;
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
}
