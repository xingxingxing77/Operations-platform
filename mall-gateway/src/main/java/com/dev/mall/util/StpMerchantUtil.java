package com.dev.mall.util;

import cn.dev33.satoken.jwt.StpLogicJwtForSimple;
import cn.dev33.satoken.stp.StpLogic;
import com.dev.mall.common.constant.MerchantConstant;

/**
 * 网关侧商家账号登录校验工具：loginType {@code merchantLogin}，与 mall-admin 的
 * {@code StpMerchantUtil} 保持同一类型标识。
 *
 * <p>为什么网关也要有一份：/mall-merchant/** 的登录审核在网关先发生，服务内
 * {@code MerchantAuthInterceptor} 是直连端口的第二道；两边共用 Redis 会话，但必须用同一个
 * loginType 才能查到同一份会话。
 */
public final class StpMerchantUtil {

    private StpMerchantUtil() {
    }

    public static final String TYPE = MerchantConstant.LOGIN_TYPE;

    public static final StpLogic stpLogic = new StpLogicJwtForSimple(TYPE);

    public static void checkLogin() {
        stpLogic.checkLogin();
    }

    /** 只读判断当前请求是否带有效的商家会话；畸形 token 等异常按未登录处理。 */
    public static boolean isLogin() {
        try {
            return stpLogic.isLogin();
        } catch (RuntimeException e) {
            return false;
        }
    }
}
