package com.dev.mall.portal.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 找回密码第二步入参（批29 第三步 C-3；契约 06 §2/§3）。
 *
 * <p>🔴 这里装的是第一步下发的 <b>256bit 一次性 reset token</b>，不是 6 位短信码：6 位码只有 100 万种组合、
 * 要靠「错 5 次作废」兜；256bit 不可枚举，这才是企业级的重置形态（06 §3「改密凭据（推荐形态）」）。
 *
 * <p>⚠️ 契约 06 §2 的 C-3 入参写的是 {@code code}，本仓落地时改名 {@code resetToken} —— 这不是随手换词，
 * 是被日志消毒器逼的：{@code WebLogSanitizer.DEFAULT_EXACT_KEYS/SUBSTR_KEYS} 里没有 {@code code}
 * （它是 {@code CommonResult} 的通用响应键名，加进敏感清单会把所有接口的 {@code code:200} 一起遮掉），
 * 而 {@code token} 在子串规则里 ⇒ 叫 {@code resetToken} 才能<b>由构造保证</b>「凭据不落日志」。
 * 🔴 前端按 {@code resetToken} 发（PC 线契约回写已登记在批29 台账）。
 *
 * <p>{@code telephone} 在这里是<b>定位凭据用的键</b>，不是「改哪个账号」的自报：真正被改的账号取自
 * 凭据本身绑定的 memberId（06 §2 C-1 那条「不接受客户端自报手机号」的口径在这里同样成立）。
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
