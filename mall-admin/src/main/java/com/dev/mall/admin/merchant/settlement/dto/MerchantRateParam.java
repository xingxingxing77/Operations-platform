package com.dev.mall.admin.merchant.settlement.dto;

import java.math.BigDecimal;

/**
 * 单商家费率覆盖修改参数（P9-04）。
 *
 * <p>字段为 null=不修改；要清空覆盖回到全局默认时用 clear 布尔（普通 null 分不清“没传”和“显式清空”）。
 */
public class MerchantRateParam {

    private BigDecimal commissionRate;

    private BigDecimal serviceFeeRate;

    private Boolean clearCommissionRate;

    private Boolean clearServiceFeeRate;

    private String remark;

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

    public Boolean getClearCommissionRate() {
        return clearCommissionRate;
    }

    public void setClearCommissionRate(Boolean clearCommissionRate) {
        this.clearCommissionRate = clearCommissionRate;
    }

    public Boolean getClearServiceFeeRate() {
        return clearServiceFeeRate;
    }

    public void setClearServiceFeeRate(Boolean clearServiceFeeRate) {
        this.clearServiceFeeRate = clearServiceFeeRate;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }
}
