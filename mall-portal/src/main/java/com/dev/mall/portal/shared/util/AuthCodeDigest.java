package com.dev.mall.portal.shared.util;

import cn.hutool.crypto.digest.DigestUtil;

/**
 * 验证码摘要的唯一计算入口：写入存储与校验比对都必须经过 {@link #of}。
 *
 * <p>如果两处各写一遍拼接式，将来任何一侧改动拼接顺序或加分隔符，
 * 都会导致所有人都验证不过，或更糟：键与值对不上却只影响个别场景、难以发现。
 * <p>为什么把 telephone 与 scene 拼进摘要：这两个上下文被绑定进哈希之后，
 * 一个场景拿到的验证码无法用于另一个场景，同一个码也不会被两个手机号共用。
 */
public final class AuthCodeDigest {

    private AuthCodeDigest() {
    }

    public static String of(String plainCode, String telephone, String scene) {
        return DigestUtil.sha256Hex(plainCode + "\n" + telephone + "\n" + scene);
    }
}
