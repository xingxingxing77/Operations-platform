package com.dev.mall.common.constant;

/**
 * 商家维度常量：平台自营保留值、商家账号状态、菜单 realm 与商家登录类型。
 *
 * <p>商家与平台是两套账号体系（D123）：商家令牌用独立 loginType {@link #LOGIN_TYPE}，
 * 与平台 {@code StpUtil} 的默认 loginType 隔离；⛔ 不复用平台账号表。
 */
public final class MerchantConstant {

    private MerchantConstant() {
    }

    /** 平台自营的保留 merchant_id：不建 ums_merchant 行（D120）。 */
    public static final long PLATFORM_MERCHANT_ID = 0L;

    /** 平台自营在前台/搜索的展示店名（merchant_id=0 不建 ums_merchant 行）。 */
    public static final String PLATFORM_MERCHANT_NAME = "平台自营";

    /** 商家账号独立登录类型（StpMerchantUtil / Sa-Token 多账号体系）。 */
    public static final String LOGIN_TYPE = "merchantLogin";

    /** 商家主数据状态：0 待审核。 */
    public static final int MERCHANT_STATUS_PENDING = 0;
    /** 商家主数据状态：1 正常。 */
    public static final int MERCHANT_STATUS_APPROVED = 1;
    /** 商家主数据状态：2 禁用。 */
    public static final int MERCHANT_STATUS_DISABLED = 2;

    /** 商家账号状态：0 禁用。 */
    public static final int USER_STATUS_DISABLED = 0;
    /** 商家账号状态：1 启用。 */
    public static final int USER_STATUS_ENABLED = 1;

    /** 平台后台菜单 realm。 */
    public static final String REALM_PLATFORM = "platform";
    /** 商家后台菜单 realm。 */
    public static final String REALM_MERCHANT = "merchant";

    /** 商家登录会话中存放 {@code MerchantContext.Identity} 的键。 */
    public static final String SESSION_MERCHANT_INFO = "merchantInfo";
}
