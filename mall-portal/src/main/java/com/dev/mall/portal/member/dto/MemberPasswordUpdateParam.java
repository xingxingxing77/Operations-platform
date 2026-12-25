package com.dev.mall.portal.member.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 已登录用户修改密码的入参。
 *
 * <p>这里<strong>故意不提供</strong> {@code telephone}/{@code memberId} 字段：被修改的账号只从登录会话取
 * （{@code getCurrentMember().getId()}）。旧端点 {@code /sso/updatePassword} 允许客户端自报手机号，
 * 唯一防线是验证码，而验证码没有实际投递通道——一旦自报手机号生效就等于账号接管。
 * 客户端多传的字段 Jackson 默认忽略，所以“自报他人手机号”的结果是被丢弃而不是报错，更不会被照着改。
 */
@Schema(description = "已登录改密入参")
public class MemberPasswordUpdateParam {

    @Schema(description = "旧密码（必填，用于二次证明身份）")
    private String oldPassword;

    @Schema(description = "新密码")
    private String newPassword;

    @Schema(description = "true=只作废其它设备的会话，保留当前这次登录；默认 false=全端登出")
    private Boolean keepCurrentSession;

    public String getOldPassword() {
        return oldPassword;
    }

    public void setOldPassword(String oldPassword) {
        this.oldPassword = oldPassword;
    }

    public String getNewPassword() {
        return newPassword;
    }

    public void setNewPassword(String newPassword) {
        this.newPassword = newPassword;
    }

    public Boolean getKeepCurrentSession() {
        return keepCurrentSession;
    }

    public void setKeepCurrentSession(Boolean keepCurrentSession) {
        this.keepCurrentSession = keepCurrentSession;
    }
}
