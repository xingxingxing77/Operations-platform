package com.dev.mall.admin.merchant.account.security;

import cn.dev33.satoken.jwt.StpLogicJwtForSimple;
import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpLogic;
import com.dev.mall.common.constant.MerchantConstant;

/**
 * 商家账号登录认证工具：Sa-Token 多账号体系下独立的 loginType {@code merchantLogin}。
 *
 * <p>与平台 {@code StpUtil} 共用同一套配置（token 头、有效期、JWT Simple 模式），但登录会话键
 * 按 loginType 隔离，两套令牌互不认账；⛔ 不把商家账号塞进 {@code StpUtil} 的 login 空间。
 */
public final class StpMerchantUtil {

    private StpMerchantUtil() {
    }

    public static final String TYPE = MerchantConstant.LOGIN_TYPE;

    /** 与平台 StpUtil 隔离的底层 StpLogic 对象（多账号体系按 loginType 分桶）。 */
    public static final StpLogic stpLogic = new StpLogicJwtForSimple(TYPE);

    public static void login(Object loginId) {
        stpLogic.login(loginId);
    }

    public static void logout() {
        stpLogic.logout();
    }

    public static void logout(Object loginId) {
        stpLogic.logout(loginId);
    }

    public static void logoutByTokenValue(String tokenValue) {
        stpLogic.logoutByTokenValue(tokenValue);
    }

    public static void checkLogin() {
        stpLogic.checkLogin();
    }

    /** 只读判断当前请求是否带有效的商家登录态；畸形 token 等异常按未登录处理。 */
    public static boolean isLogin() {
        try {
            return stpLogic.isLogin();
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static Long getLoginIdAsLong() {
        return stpLogic.getLoginIdAsLong();
    }

    public static String getTokenValue() {
        return stpLogic.getTokenValue();
    }

    public static SaTokenInfo getTokenInfo() {
        return stpLogic.getTokenInfo();
    }

    public static SaSession getSession() {
        return stpLogic.getSession();
    }

    public static SaSession getSessionByLoginId(Object loginId) {
        return stpLogic.getSessionByLoginId(loginId);
    }
}
