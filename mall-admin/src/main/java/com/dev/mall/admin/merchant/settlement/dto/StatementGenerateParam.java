package com.dev.mall.admin.merchant.settlement.dto;

/** 月结单生成参数（P9-15）；merchantId 为空表示对当月有流水或有期初余额的商家批量生成。 */
public class StatementGenerateParam {

    private String month;
    private Long merchantId;

    public String getMonth() {
        return month;
    }

    public void setMonth(String month) {
        this.month = month;
    }

    public Long getMerchantId() {
        return merchantId;
    }

    public void setMerchantId(Long merchantId) {
        this.merchantId = merchantId;
    }
}
