package com.dev.mall.portal.member.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 会员自助注销入参。
 *
 * <p>故意没有 {@code memberId} 字段：被注销的账号只从登录会话取
 * （{@code getCurrentMember().getId()}），与改密口（{@code MemberPasswordUpdateParam}）、
 * 资料口（{@code MemberProfileUpdateParam}）同一套纪律；调用方即使多传会员字段，
 * 也会被 Jackson 丢弃而不是照办。
 *
 * <p>确认强度：已登录 + 口令再校验（{@code password}，BCrypt 比对）。
 * 短信通道未接入，因此不做短信二次确认，改为要求显式确认字段 {@code confirm=true}。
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
