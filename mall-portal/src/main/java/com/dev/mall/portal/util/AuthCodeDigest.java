package com.dev.mall.portal.util;

import cn.hutool.crypto.digest.DigestUtil;

/**
 * 验证码摘要的唯一式子（批29 第二步；契约 06 §3「存储改哈希」）。
 *
 * <p>🔴 存进去与校验时比对必须走这一个方法 —— 两处各写一遍拼接式，将来任何一侧改顺序/加分隔符
 * 都会变成「所有人都验不过」或更糟的「键与值对不上但只影响某个场景」。
 * <p>为什么带 telephone 与 scene：摘要里绑进这两个上下文，拿到一个场景的码也喂不进另一个场景，
 * 且同一个码不会被两个手机号的键串用。
 */
public final class AuthCodeDigest {

    private AuthCodeDigest() {
    }

    public static String of(String plainCode, String telephone, String scene) {
        return DigestUtil.sha256Hex(plainCode + "\n" + telephone + "\n" + scene);
    }
}
