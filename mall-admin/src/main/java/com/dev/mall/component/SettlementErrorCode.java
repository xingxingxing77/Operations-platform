package com.dev.mall.component;

import com.dev.mall.common.api.IErrorCode;

/** B-MT9 结算引擎专用错误码（admin 侧发出；平台面 body code 与 HTTP 语义同值）。 */
public enum SettlementErrorCode implements IErrorCode {

    SETTLEMENT_CONFIG_NOT_INITIALIZED(409,
            "SETTLEMENT_CONFIG_NOT_INITIALIZED: 全局结算费率尚未配置，不能执行结算扫描");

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
