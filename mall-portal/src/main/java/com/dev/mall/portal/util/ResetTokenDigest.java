package com.dev.mall.portal.util;

import cn.hutool.crypto.digest.DigestUtil;

/**
 * 找回密码凭据的摘要式子（批29 第三步 C-2/C-3；契约 06 §3「改密凭据（推荐形态）」）。
 *
 * <p>🔴 与 {@link AuthCodeDigest} 分开是两个理由，不是一次疏忽：
 * {@code auth-code} 那条摘要<b>必须绑进手机号与场景</b>（键按场景分、码本身可跨号重放），
 * 而 reset token 有 256bit、<b>它自己就是不可枚举的秘密</b>，键已经按手机号分开 ⇒ 只需对 token 本身取摘要。
 * 两处各写一遍拼接式，将来一侧改顺序就成了「存得进、验不出」。
 *
 * <p>Redis 里<b>只存摘要</b> ⇒ 拿到 Redis 快照（日志、监控、被入侵的从库）不等于拿到可用凭据，
 * 这与第二步把验证码改摘要存储是同一条纪律。
 */
public final class ResetTokenDigest {

    /** token 摘要的十六进制长度（SHA-256 = 64 位），Lua 侧按这个定长切值，别改这个数 */
    public static final int TOKEN_HASH_HEX_LENGTH = 64;

    private ResetTokenDigest() {
    }

    /** 一次性 reset token 的摘要：Redis 键的比对值，也是「凭据本身不落盘」的那半 */
    public static String ofToken(String plainToken) {
        return DigestUtil.sha256Hex(plainToken);
    }

    /**
     * 发起侧 IP 的短摘要（只留前 16 位十六进制）。
     * 06 §3「弱绑定」：审计要知道「申请与确认是不是同一个来源」，但<b>不把明文 IP 写进 Redis</b>。
     * ⚪ 别把它读成「不可逆」：IPv4 空间只有 42 亿，摘要可以被算回去 —— 契约要的口径就是「不落明文 + 截断」，
     * 真要抗逆转得再加一层带服务端密钥的 HMAC（那是新增密钥配置，属第 4 步一起定的事）。
     */
    public static String ofClientIp(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return "unknown";
        }
        return DigestUtil.sha256Hex(clientIp).substring(0, 16);
    }
}
