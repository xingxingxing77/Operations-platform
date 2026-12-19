package com.dev.mall.model;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Date;

/** 商家月结单快照（商家 × 自然月唯一，按入账流水时间归月）。 */
public class OmsMerchantStatement implements Serializable {

    private Long id;

    private Long merchantId;

    /** YYYY-MM */
    private String statementMonth;

    private BigDecimal openingAvailable;

    private BigDecimal openingFrozen;

    private BigDecimal settledGross;

    private BigDecimal settledCommission;

    private BigDecimal settledServiceFee;

    private BigDecimal settledNet;

    private BigDecimal refundReversalGross;

    private BigDecimal refundReversalCommission;

    private BigDecimal refundReversalServiceFee;

    private BigDecimal refundReversalNet;

    private BigDecimal withdrawalAmount;

    private Integer withdrawalCount;

    /** 当月净佣金+服务费（开票依据，可为负） */
    private BigDecimal netServiceCharge;

    private BigDecimal closingAvailable;

    private BigDecimal closingFrozen;

    private Date generatedAt;

    private Date createTime;

    private Date updateTime;

    private static final long serialVersionUID = 1L;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getMerchantId() {
        return merchantId;
    }

    public void setMerchantId(Long merchantId) {
        this.merchantId = merchantId;
    }

    public String getStatementMonth() {
        return statementMonth;
    }

    public void setStatementMonth(String statementMonth) {
        this.statementMonth = statementMonth;
    }

    public BigDecimal getOpeningAvailable() {
        return openingAvailable;
    }

    public void setOpeningAvailable(BigDecimal openingAvailable) {
        this.openingAvailable = openingAvailable;
    }

    public BigDecimal getOpeningFrozen() {
        return openingFrozen;
    }

    public void setOpeningFrozen(BigDecimal openingFrozen) {
        this.openingFrozen = openingFrozen;
    }

    public BigDecimal getSettledGross() {
        return settledGross;
    }

    public void setSettledGross(BigDecimal settledGross) {
        this.settledGross = settledGross;
    }

    public BigDecimal getSettledCommission() {
        return settledCommission;
    }

    public void setSettledCommission(BigDecimal settledCommission) {
        this.settledCommission = settledCommission;
    }

    public BigDecimal getSettledServiceFee() {
        return settledServiceFee;
    }

    public void setSettledServiceFee(BigDecimal settledServiceFee) {
        this.settledServiceFee = settledServiceFee;
    }

    public BigDecimal getSettledNet() {
        return settledNet;
    }

    public void setSettledNet(BigDecimal settledNet) {
        this.settledNet = settledNet;
    }

    public BigDecimal getRefundReversalGross() {
        return refundReversalGross;
    }

    public void setRefundReversalGross(BigDecimal refundReversalGross) {
        this.refundReversalGross = refundReversalGross;
    }

    public BigDecimal getRefundReversalCommission() {
        return refundReversalCommission;
    }

    public void setRefundReversalCommission(BigDecimal refundReversalCommission) {
        this.refundReversalCommission = refundReversalCommission;
    }

    public BigDecimal getRefundReversalServiceFee() {
        return refundReversalServiceFee;
    }

    public void setRefundReversalServiceFee(BigDecimal refundReversalServiceFee) {
        this.refundReversalServiceFee = refundReversalServiceFee;
    }

    public BigDecimal getRefundReversalNet() {
        return refundReversalNet;
    }

    public void setRefundReversalNet(BigDecimal refundReversalNet) {
        this.refundReversalNet = refundReversalNet;
    }

    public BigDecimal getWithdrawalAmount() {
        return withdrawalAmount;
    }

    public void setWithdrawalAmount(BigDecimal withdrawalAmount) {
        this.withdrawalAmount = withdrawalAmount;
    }

    public Integer getWithdrawalCount() {
        return withdrawalCount;
    }

    public void setWithdrawalCount(Integer withdrawalCount) {
        this.withdrawalCount = withdrawalCount;
    }

    public BigDecimal getNetServiceCharge() {
        return netServiceCharge;
    }

    public void setNetServiceCharge(BigDecimal netServiceCharge) {
        this.netServiceCharge = netServiceCharge;
    }

    public BigDecimal getClosingAvailable() {
        return closingAvailable;
    }

    public void setClosingAvailable(BigDecimal closingAvailable) {
        this.closingAvailable = closingAvailable;
    }

    public BigDecimal getClosingFrozen() {
        return closingFrozen;
    }

    public void setClosingFrozen(BigDecimal closingFrozen) {
        this.closingFrozen = closingFrozen;
    }

    public Date getGeneratedAt() {
        return generatedAt;
    }

    public void setGeneratedAt(Date generatedAt) {
        this.generatedAt = generatedAt;
    }

    public Date getCreateTime() {
        return createTime;
    }

    public void setCreateTime(Date createTime) {
        this.createTime = createTime;
    }

    public Date getUpdateTime() {
        return updateTime;
    }

    public void setUpdateTime(Date updateTime) {
        this.updateTime = updateTime;
    }

}