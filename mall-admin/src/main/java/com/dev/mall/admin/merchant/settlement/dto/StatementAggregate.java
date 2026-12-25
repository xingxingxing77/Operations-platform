package com.dev.mall.admin.merchant.settlement.dto;

import java.math.BigDecimal;

/** 月结单聚合查询结果（按账本 create_time 归月，全部由 SQL 汇总）。 */
public class StatementAggregate {

    private BigDecimal openingAvailable;
    private BigDecimal openingFrozen;
    private BigDecimal monthAvailableChange;
    private BigDecimal monthFrozenChange;
    private BigDecimal settledGross;
    private BigDecimal settledCommission;
    private BigDecimal settledServiceFee;
    private BigDecimal settledNet;
    private BigDecimal refundReversalGross;
    private BigDecimal refundReversalCommission;
    private BigDecimal refundReversalServiceFee;
    private BigDecimal refundReversalNet;
    private BigDecimal withdrawalAmount;
    private Long withdrawalCount;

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

    public BigDecimal getMonthAvailableChange() {
        return monthAvailableChange;
    }

    public void setMonthAvailableChange(BigDecimal monthAvailableChange) {
        this.monthAvailableChange = monthAvailableChange;
    }

    public BigDecimal getMonthFrozenChange() {
        return monthFrozenChange;
    }

    public void setMonthFrozenChange(BigDecimal monthFrozenChange) {
        this.monthFrozenChange = monthFrozenChange;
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

    public Long getWithdrawalCount() {
        return withdrawalCount;
    }

    public void setWithdrawalCount(Long withdrawalCount) {
        this.withdrawalCount = withdrawalCount;
    }
}
