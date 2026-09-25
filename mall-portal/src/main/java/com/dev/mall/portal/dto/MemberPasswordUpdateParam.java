package com.dev.mall.portal.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 已登录改密入参（批29 甲组 C-1；契约 `E:\java-agent\mall-agent-web\plan\06` §2）。
 *
 * <p>🔴 这里**故意没有** {@code telephone}/{@code memberId} 字段：被改账号只从会话取
 * （{@code getCurrentMember().getId()}）。旧端点 {@code /sso/updatePassword} 的形状是
 * 「客户端自报手机号 + 唯一的门是验证码」，而验证码没有投递通道（06 §0.1）⇒ 一旦放白名单就是账号接管。
 * 多传的字段 Jackson 默认忽略，所以「自报别人手机号」的结果是被丢掉而不是报错，更不是照改（判据 J2）。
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
