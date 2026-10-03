package com.dev.mall.portal.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 会员自助注销入参（产品卡 P-35 「会员自助注销」）。
 *
 * <p>🔴 这里**故意没有** {@code memberId} 字段：被注销的账号只从会话取
 * （{@code getCurrentMember().getId()}）—— 与改密口（{@code MemberPasswordUpdateParam}）、
 * 资料口（{@code MemberProfileUpdateParam}）同一套纪律，多传的字段被 Jackson 丢掉而不是照办。
 *
 * <p>确认强度（用户口径）：已登录 + 口令再校验（{@code password}，BCrypt 比对）；
 * 短信通道未配 ⇒ 不做 SMS 二次确认，改为要求显式确认字段 {@code confirm=true}。
 */
@Schema(description = "会员自助注销入参（口令再校验 + 显式确认）")
public class MemberCancelParam {

    @Schema(description = "当前登录密码（必填，用于二次证明身份，BCrypt 比对）")
    private String password;

    @Schema(description = "显式确认：必须为 true 才执行（短信通道未配 ⇒ 用它代替 SMS 二次确认）")
    private Boolean confirm;

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public Boolean getConfirm() {
        return confirm;
    }

    public void setConfirm(Boolean confirm) {
        this.confirm = confirm;
    }
}
