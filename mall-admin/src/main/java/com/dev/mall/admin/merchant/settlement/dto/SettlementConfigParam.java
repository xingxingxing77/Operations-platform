package com.dev.mall.admin.merchant.settlement.dto;

import java.math.BigDecimal;

/** 全局结算配置修改参数（P9-02）；字段为 null 表示保持原值。 */
public class SettlementConfigParam {

    private BigDecimal defaultCommissionRate;

    private BigDecimal defaultServiceFeeRate;

    private BigDecimal minWithdrawalAmount;

    private String remark;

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

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }
}
