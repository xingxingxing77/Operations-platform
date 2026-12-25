package com.dev.mall.admin.merchant.settlement.service;

import java.math.BigDecimal;

/** 一次提现打款的通道上下文。 */
public class PayoutContext {

    private Long withdrawalId;
    private String withdrawalNo;
    private Long merchantId;
    private BigDecimal amount;
    private String payoutTradeNo;

    public Long getWithdrawalId() {
        return withdrawalId;
    }

    public void setWithdrawalId(Long withdrawalId) {
        this.withdrawalId = withdrawalId;
    }

    public String getWithdrawalNo() {
        return withdrawalNo;
    }

    public void setWithdrawalNo(String withdrawalNo) {
        this.withdrawalNo = withdrawalNo;
    }

    public Long getMerchantId() {
        return merchantId;
    }

    public void setMerchantId(Long merchantId) {
        this.merchantId = merchantId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public String getPayoutTradeNo() {
        return payoutTradeNo;
    }

    public void setPayoutTradeNo(String payoutTradeNo) {
        this.payoutTradeNo = payoutTradeNo;
    }
}
