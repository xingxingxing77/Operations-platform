package com.dev.mall.admin.shared;

import com.dev.mall.common.api.IErrorCode;

/** B-MT9 结算引擎专用错误码（admin 侧发出；平台面 body code 与 HTTP 语义同值）。 */
public enum SettlementErrorCode implements IErrorCode {

    SETTLEMENT_CONFIG_NOT_INITIALIZED(409,
            "SETTLEMENT_CONFIG_NOT_INITIALIZED: 全局结算费率尚未配置，不能执行结算扫描"),

    SETTLEMENT_PARAM_INVALID(400,
            "SETTLEMENT_PARAM_INVALID: 结算参数缺失或非法"),

    WITHDRAWAL_AMOUNT_INVALID(400,
            "WITHDRAWAL_AMOUNT_INVALID: 提现金额非法、低于最低额或超过可提现余额"),

    WITHDRAWAL_STATUS_CONFLICT(409,
            "WITHDRAWAL_STATUS_CONFLICT: 提现申请当前状态不允许此操作"),

    WITHDRAWAL_DUPLICATE_REQUEST(409,
            "WITHDRAWAL_DUPLICATE_REQUEST: 同一提现请求号已用于内容不一致的申请"),

    PAYOUT_CHANNEL_UNAVAILABLE(400,
            "PAYOUT_CHANNEL_UNAVAILABLE: 请求的打款通道未装配或不可用"),

    PAYOUT_VOUCHER_REQUIRED(400,
            "PAYOUT_VOUCHER_REQUIRED: 线下打款必须登记凭证或流水号"),

    STATEMENT_MONTH_INVALID(400,
            "STATEMENT_MONTH_INVALID: 月结单月份格式非法（需 YYYY-MM）"),

    STATEMENT_MONTH_NOT_CLOSED(409,
            "STATEMENT_MONTH_NOT_CLOSED: 只能生成已结束月份的月结单"),

    INVOICE_AMOUNT_ZERO(400,
            "INVOICE_AMOUNT_ZERO: 该月净佣金和服务费不大于 0，无票可开"),

    INVOICE_ALREADY_EXISTS(409,
            "INVOICE_ALREADY_EXISTS: 该商家该月已有待开票或已开票的申请"),

    INVOICE_STATUS_CONFLICT(409,
            "INVOICE_STATUS_CONFLICT: 发票申请当前状态不允许此操作"),

    INVOICE_NO_GENERATE_FAILED(409,
            "INVOICE_NO_GENERATE_FAILED: 发票申请单号生成失败，请重试");

    private final long code;
    private final String message;

    SettlementErrorCode(long code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public long getCode() {
        return code;
    }

    @Override
    public String getMessage() {
        return message;
    }
}
