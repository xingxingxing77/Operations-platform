package com.dev.mall.portal.member.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 找回密码第二步入参。
 *
 * <p>这里装的是第一步下发的 <b>256bit 一次性 reset token</b>，不是 6 位短信码：6 位码只有 100 万种组合，
 * 要靠「错 5 次作废」兜底；256bit 不可枚举，是更安全的重置凭据形态。
 *
 * <p>字段名用 {@code resetToken} 而不是 {@code code}，是日志消毒器决定的：
 * {@code WebLogSanitizer.DEFAULT_EXACT_KEYS/SUBSTR_KEYS} 不能加 {@code code}
 * （它是 {@code CommonResult} 的通用响应键名，加进敏感清单会把所有接口的 {@code code:200} 一起遮掉），
 * 而 {@code token} 在敏感子串规则里——叫 {@code resetToken} 才能由构造保证「凭据不落日志」。
 * 前端须按 {@code resetToken} 传。
 *
 * <p>{@code telephone} 在这里是<b>定位凭据用的键</b>，不是「改哪个账号」的自报：真正被改的账号取自
 * 凭据本身绑定的 memberId，不接受客户端自报手机号（包括指定改别人的号）。
 */
@Schema(description = "找回密码确认入参")
public class MemberPasswordResetConfirmParam {

    @Schema(description = "手机号（11 位数字，与申请时同一个号）")
    private String telephone;

    @Schema(description = "第一步下发的 256bit 一次性 reset token")
    private String resetToken;

    @Schema(description = "新密码")
    private String newPassword;

    public String getTelephone() {
        return telephone;
    }

    public void setTelephone(String telephone) {
        this.telephone = telephone;
    }

    public String getResetToken() {
        return resetToken;
    }

    public void setResetToken(String resetToken) {
        this.resetToken = resetToken;
    }

    public String getNewPassword() {
        return newPassword;
    }

    public void setNewPassword(String newPassword) {
        this.newPassword = newPassword;
    }
}
