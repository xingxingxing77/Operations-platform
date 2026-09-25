package com.dev.mall.portal.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 找回密码第一步入参（批29 第三步 C-2；契约 {@code E:\java-agent\mall-agent-web\plan\06} §2）。
 *
 * <p>🔴 这条口的响应<b>与手机号有没有注册无关</b>（06 §5 反枚举 / 判据 J3）：两个分支返回同一个
 * {@code CommonResult} 实例形状。所以这里不能加「账号是否存在」的回执字段，也不能给已注册的号多回一句话。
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
