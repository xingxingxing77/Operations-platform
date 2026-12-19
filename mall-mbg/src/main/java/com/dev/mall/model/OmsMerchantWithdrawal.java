package com.dev.mall.model;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Date;

/** 商家提现申请：0待审核 1审核通过待打款 2已打款 3已拒绝 4已取消。 */
public class OmsMerchantWithdrawal implements Serializable {

    private Long id;

    private String withdrawalNo;

    private Long merchantId;

    private BigDecimal amount;

    /** 0待审核 1审核通过待打款 2已打款 3已拒绝 4已取消 */
    private Integer status;

    /** 商家幂等请求号 */
    private String requestNo;

    private String applyRemark;

    private String reviewBy;

    private Date reviewTime;

    private String reviewRemark;

    /** offline/local */
    private String payoutChannel;

    private String payoutTradeNo;

    private String payoutVoucher;

    private String payoutBy;

    private Date payoutTime;

    private String lastError;

    private Date createTime;

    private Date updateTime;

    private static final long serialVersionUID = 1L;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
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

    public Integer getStatus() {
        return status;
    }

    public void setStatus(Integer status) {
        this.status = status;
    }

    public String getRequestNo() {
        return requestNo;
    }

    public void setRequestNo(String requestNo) {
        this.requestNo = requestNo;
    }

    public String getApplyRemark() {
        return applyRemark;
    }

    public void setApplyRemark(String applyRemark) {
        this.applyRemark = applyRemark;
    }

    public String getReviewBy() {
        return reviewBy;
    }

    public void setReviewBy(String reviewBy) {
        this.reviewBy = reviewBy;
    }

    public Date getReviewTime() {
        return reviewTime;
    }

    public void setReviewTime(Date reviewTime) {
        this.reviewTime = reviewTime;
    }

    public String getReviewRemark() {
        return reviewRemark;
    }

    public void setReviewRemark(String reviewRemark) {
        this.reviewRemark = reviewRemark;
    }

    public String getPayoutChannel() {
        return payoutChannel;
    }

    public void setPayoutChannel(String payoutChannel) {
        this.payoutChannel = payoutChannel;
    }

    public String getPayoutTradeNo() {
        return payoutTradeNo;
    }

    public void setPayoutTradeNo(String payoutTradeNo) {
        this.payoutTradeNo = payoutTradeNo;
    }

    public String getPayoutVoucher() {
        return payoutVoucher;
    }

    public void setPayoutVoucher(String payoutVoucher) {
        this.payoutVoucher = payoutVoucher;
    }

    public String getPayoutBy() {
        return payoutBy;
    }

    public void setPayoutBy(String payoutBy) {
        this.payoutBy = payoutBy;
    }

    public Date getPayoutTime() {
        return payoutTime;
    }

    public void setPayoutTime(Date payoutTime) {
        this.payoutTime = payoutTime;
    }

    public String getLastError() {
        return lastError;
    }

    public void setLastError(String lastError) {
        this.lastError = lastError;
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