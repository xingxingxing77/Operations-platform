package com.dev.mall.admin.merchant.settlement.dto;

/** 平台提现打款参数（P9-14）：channel=offline（线下登记，必须带 voucher）或 local（本地模拟通道）。 */
public class WithdrawalPayoutParam {

    private String channel;
    private String voucher;
    private String remark;

    public String getChannel() {
        return channel;
    }

    public void setChannel(String channel) {
        this.channel = channel;
    }

    public String getVoucher() {
        return voucher;
    }

    public void setVoucher(String voucher) {
        this.voucher = voucher;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }
}
