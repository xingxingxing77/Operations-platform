package com.dev.mall.common.context;

import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.constant.MerchantConstant;
import com.dev.mall.common.exception.ApiException;

/**
 * 商家请求上下文：商家面拦截器校验通过后写入，请求结束后清理。
 *
 * <p>关键约束：商家接口的 merchantId 只从本线程上下文取；请求体、查询参数、请求头里自报的
 * merchantId 一律不采信。服务层拿不到上下文时按未登录拒绝（fail-closed），不许回退到入参。
 */
public final class MerchantContext {

    /** 平台自营保留值，等价于 {@link MerchantConstant#PLATFORM_MERCHANT_ID}。 */
    public static final long PLATFORM_MERCHANT_ID = MerchantConstant.PLATFORM_MERCHANT_ID;

    private static final ThreadLocal<Identity> HOLDER = new ThreadLocal<>();

    private MerchantContext() {
    }

    /** 写入当前请求的商家身份；由商家面拦截器在进入控制器前调用。 */
    public static void set(Identity identity) {
        HOLDER.set(identity);
    }

    /** 请求结束清理，避免线程复用把上一请求的商家身份带给下一请求。 */
    public static void clear() {
        HOLDER.remove();
    }

    /** 返回当前商家身份；没有上下文时返回 null。 */
    public static Identity current() {
        return HOLDER.get();
    }

    /** 返回当前商家身份；缺少上下文时按未登录拒绝。 */
    public static Identity require() {
        Identity identity = HOLDER.get();
        if (identity == null) {
            throw new ApiException(ResultCode.UNAUTHORIZED);
        }
        return identity;
    }

    /** 当前已认证的商家身份快照（同时作为商家登录会话里保存的对象）。 */
    public static final class Identity {

        private Long merchantId;
        private Long merchantUserId;
        private String username;
        private String role;
        private String nickName;

        public Identity() {
        }

        public Identity(Long merchantId, Long merchantUserId, String username, String role, String nickName) {
            this.merchantId = merchantId;
            this.merchantUserId = merchantUserId;
            this.username = username;
            this.role = role;
            this.nickName = nickName;
        }

        public Long getMerchantId() {
            return merchantId;
        }

        public void setMerchantId(Long merchantId) {
            this.merchantId = merchantId;
        }

        public Long getMerchantUserId() {
            return merchantUserId;
        }

        public void setMerchantUserId(Long merchantUserId) {
            this.merchantUserId = merchantUserId;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getRole() {
            return role;
        }

        public void setRole(String role) {
            this.role = role;
        }

        public String getNickName() {
            return nickName;
        }

        public void setNickName(String nickName) {
            this.nickName = nickName;
        }
    }
}
