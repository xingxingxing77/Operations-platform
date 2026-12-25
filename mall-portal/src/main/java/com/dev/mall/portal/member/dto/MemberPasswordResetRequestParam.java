package com.dev.mall.portal.member.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 找回密码第一步入参。
 *
 * <p>该接口的响应与手机号是否已注册无关：注册与否都返回相同形状的 {@code CommonResult}，防止枚举探测账号。
 * 因此本 DTO 不能添加「账号是否存在」之类的回执字段，响应也不能对已注册号码多透露信息。
 */
@Schema(description = "找回密码申请入参")
public class MemberPasswordResetRequestParam {

    @Schema(description = "手机号（11 位数字）")
    private String telephone;

    public String getTelephone() {
        return telephone;
    }

    public void setTelephone(String telephone) {
        this.telephone = telephone;
    }
}
