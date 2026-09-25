package com.dev.mall.portal.constant;

import com.dev.mall.common.exception.Asserts;

/**
 * 验证码场景（批29 第二步 C-4；契约 {@code E:\java-agent\mall-agent-web\plan\06} §3「场景隔离」）。
 *
 * <p>🔴 为什么必须有这个：改前只有一个键前缀常量（注册与改密共用一把码），一旦接上短信通道，
 * 「申请注册」拿到的码可以直接喂给改密 —— 那是混淆代理。键里带 scene 之后，两个场景的码、
 * 频控与试错计数物理分开（否则注册侧试错会把改密侧配额烧掉，互相烧配额也是一种拒服）。
 */
public final class AuthCodeScene {

    /** 注册验证码（**默认值**：H5 现在打 {@code /sso/getAuthCode?telephone=} 不传 scene，必须照旧能跑） */
    public static final String REGISTER = "register";
    /** 改密/找回验证码 */
    public static final String PWD_RESET = "pwd-reset";

    private AuthCodeScene() {
    }

    /** null/空 ⇒ 按 {@link #REGISTER}（不破坏既有请求形状）；非两个已知值之一 ⇒ 走本仓统一的失败体（不是 500 未知异常）。 */
    public static String normalize(String scene) {
        if (scene == null || scene.isBlank()) {
            return REGISTER;
        }
        String value = scene.trim();
        if (REGISTER.equals(value) || PWD_RESET.equals(value)) {
            return value;
        }
        Asserts.fail("验证码场景不支持");
        return value; // 不可达：Asserts.fail 抛异常
    }
}
