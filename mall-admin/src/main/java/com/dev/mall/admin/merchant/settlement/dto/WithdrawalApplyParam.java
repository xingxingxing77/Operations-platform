package com.dev.mall.admin.merchant.settlement.dto;

import java.math.BigDecimal;

/** 商家提现申请参数（M9-04）。 */
public class WithdrawalApplyParam {

    private BigDecimal amount;
    private String requestNo;
    private String remark;

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public String getRequestNo() {
        return requestNo;
    }

    public void setRequestNo(String requestNo) {
        this.requestNo = requestNo;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }
}
