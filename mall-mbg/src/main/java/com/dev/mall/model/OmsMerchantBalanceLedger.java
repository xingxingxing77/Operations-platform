package com.dev.mall.model;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Date;

/** 商家余额变动流水（不可变账本）；biz_no 唯一幂等。 */
public class OmsMerchantBalanceLedger implements Serializable {

    private Long id;

    private Long merchantId;

    /** SETTLE/REFUND_REVERSAL/WITHDRAW_APPLY/WITHDRAW_CANCEL/WITHDRAW_REJECT/WITHDRAW_PAYOUT */
    private String entryType;

    /** 业务幂等号 */
    private String bizNo;

    private Long subOrderId;

    private Long returnApplyId;

    private Long withdrawalId;

    /** 可用余额变动（有符号） */
    private BigDecimal amount;

    /** 冻结余额变动（有符号） */
    private BigDecimal frozenChange;

    private BigDecimal availableAfter;

    private BigDecimal frozenAfter;

    private BigDecimal grossAmount;

    private BigDecimal commissionAmount;

    private BigDecimal serviceFeeAmount;

    private String remark;

    private Date createTime;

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

    public String getEntryType() {
        return entryType;
    }

    public void setEntryType(String entryType) {
        this.entryType = entryType;
    }

    public String getBizNo() {
        return bizNo;
    }

    public void setBizNo(String bizNo) {
        this.bizNo = bizNo;
    }

    public Long getSubOrderId() {
        return subOrderId;
    }

    public void setSubOrderId(Long subOrderId) {
        this.subOrderId = subOrderId;
    }

    public Long getReturnApplyId() {
        return returnApplyId;
    }

    public void setReturnApplyId(Long returnApplyId) {
        this.returnApplyId = returnApplyId;
    }

    public Long getWithdrawalId() {
        return withdrawalId;
    }

    public void setWithdrawalId(Long withdrawalId) {
        this.withdrawalId = withdrawalId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public BigDecimal getFrozenChange() {
        return frozenChange;
    }

    public void setFrozenChange(BigDecimal frozenChange) {
        this.frozenChange = frozenChange;
    }

    public BigDecimal getAvailableAfter() {
        return availableAfter;
    }

    public void setAvailableAfter(BigDecimal availableAfter) {
        this.availableAfter = availableAfter;
    }

    public BigDecimal getFrozenAfter() {
        return frozenAfter;
    }

    public void setFrozenAfter(BigDecimal frozenAfter) {
        this.frozenAfter = frozenAfter;
    }

    public BigDecimal getGrossAmount() {
        return grossAmount;
    }

    public void setGrossAmount(BigDecimal grossAmount) {
        this.grossAmount = grossAmount;
    }

    public BigDecimal getCommissionAmount() {
        return commissionAmount;
    }

    public void setCommissionAmount(BigDecimal commissionAmount) {
        this.commissionAmount = commissionAmount;
    }

    public BigDecimal getServiceFeeAmount() {
        return serviceFeeAmount;
    }

    public void setServiceFeeAmount(BigDecimal serviceFeeAmount) {
        this.serviceFeeAmount = serviceFeeAmount;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }

    public Date getCreateTime() {
        return createTime;
    }

    public void setCreateTime(Date createTime) {
        this.createTime = createTime;
    }

}