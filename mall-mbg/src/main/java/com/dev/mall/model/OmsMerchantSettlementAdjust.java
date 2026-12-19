package com.dev.mall.model;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Date;

/** 子单结算退款冲减明细：一售后单一行；PRE_SETTLE 仅标记已计入结算，POST_SETTLE 才是结算后冲减。 */
public class OmsMerchantSettlementAdjust implements Serializable {

    private Long id;

    private Long settlementId;

    private Long subOrderId;

    private Long merchantId;

    /** oms_order_return_apply.id */
    private Long returnApplyId;

    /** PRE_SETTLE/POST_SETTLE */
    private String phase;

    private BigDecimal refundedBuyerAmount;

    private BigDecimal reversedPlatformSubsidy;

    private BigDecimal reversedFreightAmount;

    private BigDecimal reversedGrossAmount;

    private BigDecimal reversedGoodsBaseAmount;

    private BigDecimal reversedCommissionAmount;

    private BigDecimal reversedServiceFeeAmount;

    private BigDecimal netReversalAmount;

    private Date createTime;

    private static final long serialVersionUID = 1L;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getSettlementId() {
        return settlementId;
    }

    public void setSettlementId(Long settlementId) {
        this.settlementId = settlementId;
    }

    public Long getSubOrderId() {
        return subOrderId;
    }

    public void setSubOrderId(Long subOrderId) {
        this.subOrderId = subOrderId;
    }

    public Long getMerchantId() {
        return merchantId;
    }

    public void setMerchantId(Long merchantId) {
        this.merchantId = merchantId;
    }

    public Long getReturnApplyId() {
        return returnApplyId;
    }

    public void setReturnApplyId(Long returnApplyId) {
        this.returnApplyId = returnApplyId;
    }

    public String getPhase() {
        return phase;
    }

    public void setPhase(String phase) {
        this.phase = phase;
    }

    public BigDecimal getRefundedBuyerAmount() {
        return refundedBuyerAmount;
    }

    public void setRefundedBuyerAmount(BigDecimal refundedBuyerAmount) {
        this.refundedBuyerAmount = refundedBuyerAmount;
    }

    public BigDecimal getReversedPlatformSubsidy() {
        return reversedPlatformSubsidy;
    }

    public void setReversedPlatformSubsidy(BigDecimal reversedPlatformSubsidy) {
        this.reversedPlatformSubsidy = reversedPlatformSubsidy;
    }

    public BigDecimal getReversedFreightAmount() {
        return reversedFreightAmount;
    }

    public void setReversedFreightAmount(BigDecimal reversedFreightAmount) {
        this.reversedFreightAmount = reversedFreightAmount;
    }

    public BigDecimal getReversedGrossAmount() {
        return reversedGrossAmount;
    }

    public void setReversedGrossAmount(BigDecimal reversedGrossAmount) {
        this.reversedGrossAmount = reversedGrossAmount;
    }

    public BigDecimal getReversedGoodsBaseAmount() {
        return reversedGoodsBaseAmount;
    }

    public void setReversedGoodsBaseAmount(BigDecimal reversedGoodsBaseAmount) {
        this.reversedGoodsBaseAmount = reversedGoodsBaseAmount;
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

    public BigDecimal getNetReversalAmount() {
        return netReversalAmount;
    }

    public void setNetReversalAmount(BigDecimal netReversalAmount) {
        this.netReversalAmount = netReversalAmount;
    }

    public Date getCreateTime() {
        return createTime;
    }

    public void setCreateTime(Date createTime) {
        this.createTime = createTime;
    }

}