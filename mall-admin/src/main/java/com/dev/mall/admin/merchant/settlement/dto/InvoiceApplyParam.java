package com.dev.mall.admin.merchant.settlement.dto;

/** 商家发票申请参数（M9-10）；月份与金额取月结单，不接受请求体自报。 */
public class InvoiceApplyParam {

    private Long statementId;
    private String title;
    private String taxNo;

    public Long getStatementId() {
        return statementId;
    }

    public void setStatementId(Long statementId) {
        this.statementId = statementId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getTaxNo() {
        return taxNo;
    }

    public void setTaxNo(String taxNo) {
        this.taxNo = taxNo;
    }
}
