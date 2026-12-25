package com.dev.mall.portal.shared.constant;

import com.dev.mall.common.exception.Asserts;

/**
 * 验证码场景常量。
 *
 * <p>为什么必须区分场景：此前 Redis 键前缀只有一个，注册与改密共用同一把验证码，
 * 一旦接入短信通道，「申请注册」拿到的码可以被直接用于改密，属于冒用。
 * Redis 键里带上 scene 后，两个场景的验证码、频控与试错计数完全分开；
 * 否则一侧的试错会耗尽另一侧的配额，互相影响等于变相拒绝服务。
 */
public final class AuthCodeScene {

    /** 注册验证码。同时是默认值：前端 {@code /sso/getAuthCode?telephone=} 可以不传 scene，必须保持兼容 */
    public static final String REGISTER = "register";
    /** 改密/找回验证码 */
    public static final String PWD_RESET = "pwd-reset";

    private AuthCodeScene() {
    }

    /** 归一化场景值：null 或空按 {@link #REGISTER} 处理（兼容既有请求形状）；不是两个已知值之一时按统一失败响应返回，而不是抛 500 未知异常。 */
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
