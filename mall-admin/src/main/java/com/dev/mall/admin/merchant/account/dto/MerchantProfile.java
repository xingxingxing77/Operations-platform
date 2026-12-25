package com.dev.mall.admin.merchant.account.dto;

import lombok.Data;

/**
 * 商家当前登录态资料（GET /merchant/profile）。
 *
 * <p>只返回当前令牌对应商家的资料；不返回账号 password，也不暴露其他商家字段。
 */
@Data
public class MerchantProfile {

    private Long merchantId;

    private String merchantNo;

    private String name;

    private String contactName;

    private String contactPhone;

    private Integer merchantStatus;

    private Long merchantUserId;

    private String username;

    private String nickName;

    private String role;
}
