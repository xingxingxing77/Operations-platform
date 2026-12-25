package com.dev.mall.admin.merchant.settlement.dto;

/** 手动/定时结算扫描结果（P9-06）。 */
public class SettlementRunResult {

    private int settledCount;
    private int skippedCount;
    private int reversedCount;

    public SettlementRunResult() {
    }

    public SettlementRunResult(int settledCount, int skippedCount, int reversedCount) {
        this.settledCount = settledCount;
        this.skippedCount = skippedCount;
        this.reversedCount = reversedCount;
    }

    public int getSettledCount() {
        return settledCount;
    }

    public void setSettledCount(int settledCount) {
        this.settledCount = settledCount;
    }

    public int getSkippedCount() {
        return skippedCount;
    }

    public void setSkippedCount(int skippedCount) {
        this.skippedCount = skippedCount;
    }

    public int getReversedCount() {
        return reversedCount;
    }

    public void setReversedCount(int reversedCount) {
        this.reversedCount = reversedCount;
    }
}
