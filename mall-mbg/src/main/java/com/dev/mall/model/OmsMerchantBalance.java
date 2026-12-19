package com.dev.mall.model;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Date;

/** 商家余额账户（可提现/冻结/累计）；available 可为负=欠款。 */
public class OmsMerchantBalance implements Serializable {

    private Long merchantId;

    /** 可提现余额；可为负=欠款 */
    private BigDecimal availableAmount;

    /** 提现冻结中 */
    private BigDecimal frozenAmount;

    /** 累计结算入账净额 */
    private BigDecimal totalSettledAmount;

    /** 累计退款冲减净额 */
    private BigDecimal totalReversedAmount;

    /** 累计已打款 */
    private BigDecimal totalWithdrawnAmount;

    private Date createTime;

    private Date updateTime;

    private static final long serialVersionUID = 1L;

    public Long getMerchantId() {
        return merchantId;
    }

    public void setMerchantId(Long merchantId) {
        this.merchantId = merchantId;
    }

    public BigDecimal getAvailableAmount() {
        return availableAmount;
    }

    public void setAvailableAmount(BigDecimal availableAmount) {
        this.availableAmount = availableAmount;
    }

    public BigDecimal getFrozenAmount() {
        return frozenAmount;
    }

    public void setFrozenAmount(BigDecimal frozenAmount) {
        this.frozenAmount = frozenAmount;
    }

    public BigDecimal getTotalSettledAmount() {
        return totalSettledAmount;
    }

    public void setTotalSettledAmount(BigDecimal totalSettledAmount) {
        this.totalSettledAmount = totalSettledAmount;
    }

    public BigDecimal getTotalReversedAmount() {
        return totalReversedAmount;
    }

    public void setTotalReversedAmount(BigDecimal totalReversedAmount) {
        this.totalReversedAmount = totalReversedAmount;
    }

    public BigDecimal getTotalWithdrawnAmount() {
        return totalWithdrawnAmount;
    }

    public void setTotalWithdrawnAmount(BigDecimal totalWithdrawnAmount) {
        this.totalWithdrawnAmount = totalWithdrawnAmount;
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