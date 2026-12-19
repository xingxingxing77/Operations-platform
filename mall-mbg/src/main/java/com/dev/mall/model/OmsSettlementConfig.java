package com.dev.mall.model;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Date;

/** 全局结算配置（单行 id=1）：默认佣金率/服务费率、最低提现额、首次配置标记与两个扫描游标。 */
public class OmsSettlementConfig implements Serializable {

    /** 固定 1 */
    private Long id;

    /** 全局默认佣金率（0.0500=5%） */
    private BigDecimal defaultCommissionRate;

    /** 全局默认平台服务费率 */
    private BigDecimal defaultServiceFeeRate;

    /** 最低提现金额 */
    private BigDecimal minWithdrawalAmount;

    /** 0=未显式配置费率（不结算） 1=已配置 */
    private Integer configured;

    /** 结算扫描游标 oms_sub_order.id */
    private Long settleCursor;

    /** 冲减扫描游标 oms_order_return_apply.id */
    private Long reversalCursor;

    /** 最后修改人账号 */
    private String updatedBy;

    private Date createTime;

    private Date updateTime;

    private static final long serialVersionUID = 1L;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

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

    public Long getSettleCursor() {
        return settleCursor;
    }

    public void setSettleCursor(Long settleCursor) {
        this.settleCursor = settleCursor;
    }

    public Long getReversalCursor() {
        return reversalCursor;
    }

    public void setReversalCursor(Long reversalCursor) {
        this.reversalCursor = reversalCursor;
    }

    public String getUpdatedBy() {
        return updatedBy;
    }

    public void setUpdatedBy(String updatedBy) {
        this.updatedBy = updatedBy;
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