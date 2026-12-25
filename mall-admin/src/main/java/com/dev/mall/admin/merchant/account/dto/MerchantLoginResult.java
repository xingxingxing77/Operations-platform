package com.dev.mall.admin.merchant.account.dto;

import lombok.Data;

/**
 * 商家登录结果：成功带 token/tokenHead 与商家身份；失败带稳定拒码与中文说明。
 *
 * <p>失败码用 {@code MERCHANT_UNAUTHENTICATED}（账号或口令不对）与 {@code MERCHANT_DISABLED}
 * （商家未审核/禁用或账号禁用），控制器按 HTTP 401 写出，不让登录失败冒成业务 200。
 */
@Data
public class MerchantLoginResult {

    private boolean success;

    private String failureCode;

    private String failureMessage;

    private String token;

    private String tokenHead;

    private Long merchantId;

    private String username;

    private String role;

    public static MerchantLoginResult fail(String code, String message) {
        MerchantLoginResult result = new MerchantLoginResult();
        result.setSuccess(false);
        result.setFailureCode(code);
        result.setFailureMessage(message);
        return result;
    }
}
