package com.dev.mall.admin.merchant.settlement.dto;

/** 平台拒绝开票参数（P9-21）。 */
public class InvoiceRejectParam {

    private String remark;

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }
}
