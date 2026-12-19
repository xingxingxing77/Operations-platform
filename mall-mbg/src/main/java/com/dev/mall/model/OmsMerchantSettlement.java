package com.dev.mall.model;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Date;

/** 子单结算记录：一子单一行，含结算时金额、佣金/服务费与累计退款冲减。 */
public class OmsMerchantSettlement implements Serializable {

    private Long id;

    /** oms_sub_order.id */
    private Long subOrderId;

    private Long parentOrderId;

    private Long merchantId;

    /** 结算时商家应得（已扣结算前退款） */
    private BigDecimal merchantGrossAmount;

    /** 结算时计佣基数=商品额-促销（已扣结算前退款商品部分） */
    private BigDecimal goodsBaseAmount;

    private BigDecimal commissionRate;

    private BigDecimal commissionAmount;

    private BigDecimal serviceFeeRate;

    private BigDecimal serviceFeeAmount;

    /** 入账净额=gross-commission-service_fee */
    private BigDecimal settledAmount;

    private BigDecimal reversedGrossAmount;

    private BigDecimal reversedCommissionAmount;

    private BigDecimal reversedServiceFeeAmount;

    private BigDecimal reversedNetAmount;

    /** 1已结算 2已全额冲回 3无可结算金额 */
    private Integer status;

    private Date settledAt;

    private Date createTime;

    private Date updateTime;

    private static final long serialVersionUID = 1L;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getSubOrderId() {
        return subOrderId;
    }

    public void setSubOrderId(Long subOrderId) {
        this.subOrderId = subOrderId;
    }

    public Long getParentOrderId() {
        return parentOrderId;
    }

    public void setParentOrderId(Long parentOrderId) {
        this.parentOrderId = parentOrderId;
    }

    public Long getMerchantId() {
        return merchantId;
    }

    public void setMerchantId(Long merchantId) {
        this.merchantId = merchantId;
    }

    public BigDecimal getMerchantGrossAmount() {
        return merchantGrossAmount;
    }

    public void setMerchantGrossAmount(BigDecimal merchantGrossAmount) {
        this.merchantGrossAmount = merchantGrossAmount;
    }

    public BigDecimal getGoodsBaseAmount() {
        return goodsBaseAmount;
    }

    public void setGoodsBaseAmount(BigDecimal goodsBaseAmount) {
        this.goodsBaseAmount = goodsBaseAmount;
    }

    public BigDecimal getCommissionRate() {
        return commissionRate;
    }

    public void setCommissionRate(BigDecimal commissionRate) {
        this.commissionRate = commissionRate;
    }

    public BigDecimal getCommissionAmount() {
        return commissionAmount;
    }

    public void setCommissionAmount(BigDecimal commissionAmount) {
        this.commissionAmount = commissionAmount;
    }

    public BigDecimal getServiceFeeRate() {
        return serviceFeeRate;
    }

    public void setServiceFeeRate(BigDecimal serviceFeeRate) {
        this.serviceFeeRate = serviceFeeRate;
    }

    public BigDecimal getServiceFeeAmount() {
        return serviceFeeAmount;
    }

    public void setServiceFeeAmount(BigDecimal serviceFeeAmount) {
        this.serviceFeeAmount = serviceFeeAmount;
    }

    public BigDecimal getSettledAmount() {
        return settledAmount;
    }

    public void setSettledAmount(BigDecimal settledAmount) {
        this.settledAmount = settledAmount;
    }

    public BigDecimal getReversedGrossAmount() {
        return reversedGrossAmount;
    }

    public void setReversedGrossAmount(BigDecimal reversedGrossAmount) {
        this.reversedGrossAmount = reversedGrossAmount;
    }

    public BigDecimal getReversedCommissionAmount() {
        return reversedCommissionAmount;
    }

    public void setReversedCommissionAmount(BigDecimal reversedCommissionAmount) {
        this.reversedCommissionAmount = reversedCommissionAmount;
    }

    public BigDecimal getReversedServiceFeeAmount() {
        return reversedServiceFeeAmount;
    }

    public void setReversedServiceFeeAmount(BigDecimal reversedServiceFeeAmount) {
        this.reversedServiceFeeAmount = reversedServiceFeeAmount;
    }

    public BigDecimal getReversedNetAmount() {
        return reversedNetAmount;
    }

    public void setReversedNetAmount(BigDecimal reversedNetAmount) {
        this.reversedNetAmount = reversedNetAmount;
    }

    public Integer getStatus() {
        return status;
    }

    public void setStatus(Integer status) {
        this.status = status;
    }

    public Date getSettledAt() {
        return settledAt;
    }

    public void setSettledAt(Date settledAt) {
        this.settledAt = settledAt;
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