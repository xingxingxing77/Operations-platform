package com.dev.mall.portal.shared.util;

import cn.hutool.crypto.digest.DigestUtil;

/**
 * 找回密码凭据的摘要工具。
 *
 * <p>与 {@link AuthCodeDigest} 分开是刻意的，不是重复实现：
 * 验证码那条摘要必须绑定手机号与场景（键按场景分开，码本身可能跨手机号重放）；
 * 而 reset token 有 256 位、本身不可枚举，键已按手机号分开，只需对 token 本身取摘要。
 * 两处各自独立实现拼接逻辑，避免将来一侧改动后出现「存得进、验不出」。
 *
 * <p>Redis 里只存摘要：拿到 Redis 快照（日志、监控、被入侵的从库）不等于拿到可用凭据，
 * 与验证码改摘要存储是同一条纪律。
 */
public final class ResetTokenDigest {

    /** token 摘要的十六进制长度（SHA-256 = 64 个十六进制字符）；Redis Lua 脚本按这个定长切值，不可改动。 */
    public static final int TOKEN_HASH_HEX_LENGTH = 64;

    private ResetTokenDigest() {
    }

    /** 一次性 reset token 的摘要，作为 Redis 键的比对值；凭据明文不写入任何存储。 */
    public static String ofToken(String plainToken) {
        return DigestUtil.sha256Hex(plainToken);
    }

    /**
     * 发起侧 IP 的短摘要（只保留前 16 位十六进制字符）。
     * 用于审计「申请与确认是否来自同一来源」，同时不把明文 IP 写进 Redis。
     * 注意它并非不可逆：IPv4 空间只有 42 亿，摘要可以被枚举还原；
     * 这里的约束只是「不存明文 + 截断」，若要抗还原需要再加一层带服务端密钥的 HMAC。
     */
    public static String ofClientIp(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return "unknown";
        }
        return DigestUtil.sha256Hex(clientIp).substring(0, 16);
    }
}
