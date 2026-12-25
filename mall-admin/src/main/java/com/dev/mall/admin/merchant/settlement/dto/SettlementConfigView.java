package com.dev.mall.admin.merchant.settlement.dto;

import java.math.BigDecimal;
import java.util.Date;

/** 全局结算配置视图（P9-01/P9-02）。 */
public class SettlementConfigView {

    private BigDecimal defaultCommissionRate;

    private BigDecimal defaultServiceFeeRate;

    private BigDecimal minWithdrawalAmount;

    private Integer configured;

    private String updatedBy;

    private Date updateTime;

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

    public Integer getConfigured() {
        return configured;
    }

    public void setConfigured(Integer configured) {
        this.configured = configured;
    }

    public String getUpdatedBy() {
        return updatedBy;
    }

    public void setUpdatedBy(String updatedBy) {
        this.updatedBy = updatedBy;
    }

    public Date getUpdateTime() {
        return updateTime;
    }

    public void setUpdateTime(Date updateTime) {
        this.updateTime = updateTime;
    }
}
