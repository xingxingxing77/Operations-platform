package com.dev.mall.common.api;

/**
 * 商家面稳定错误码：错误码即 HTTP 状态码的语义来源（MerchantHttpStatusAdvice 按 code 落状态）。
 *
 * <p>码一旦下发不改字；新增按批次向 {@code docs/api/error-codes.md} §F 同步。
 */
public enum MerchantErrorCode implements IErrorCode {

    /** 资源不存在或不属于当前商家（统一 404，不区分“存在但无权”）。 */
    MERCHANT_RESOURCE_NOT_FOUND(404, "MERCHANT_RESOURCE_NOT_FOUND: 资源不存在或不属于当前商家"),

    /** 商家面操作越界（如试图修改商品归属商家）。 */
    MERCHANT_FORBIDDEN(403, "MERCHANT_FORBIDDEN: 当前商家无权执行此操作"),

    /** 商品仍有有效购物车或在途订单（父单 0/1/2），禁止更换商家。 */
    PMS_PRODUCT_MERCHANT_CHANGE_BLOCKED(409,
            "PMS_PRODUCT_MERCHANT_CHANGE_BLOCKED: 商品仍有有效购物车或在途订单，禁止更换商家"),

    /** 结算时商品当前归属商家与购物车快照不一致，要求刷新购物车。 */
    ORDER_MERCHANT_CHANGED(409,
            "ORDER_MERCHANT_CHANGED: 购物车中商品归属商家已变化，请刷新购物车后重试"),

    /** 子单状态冲突（如发货时子单已不是待发货、重复发货）。 */
    SUB_ORDER_STATUS_CONFLICT(409,
            "SUB_ORDER_STATUS_CONFLICT: 子单状态冲突，当前状态不允许该操作"),

    /** 售后单状态冲突（当前状态不允许此操作或重复仲裁）。 */
    RETURN_APPLY_STATUS_CONFLICT(409,
            "RETURN_APPLY_STATUS_CONFLICT: 售后单当前状态不允许此操作"),

    /** 累计退款额度超过明细行实付或子单商品实付，或退货数量超过购买数量。 */
    RETURN_APPLY_OVER_REFUND(409,
            "RETURN_APPLY_OVER_REFUND: 累计退款额度或退货数量超过可退上限"),

    /** 同一退款请求号已用于不同的售后申请。 */
    RETURN_APPLY_DUPLICATE_REQUEST(409,
            "RETURN_APPLY_DUPLICATE_REQUEST: 退款请求号已存在且申请内容不一致"),

    /** 申诉或平台仲裁超过可配置时限。 */
    RETURN_APPLY_ARBITRATION_EXPIRED(409,
            "RETURN_APPLY_ARBITRATION_EXPIRED: 售后申诉或仲裁已超过时限"),

    /** 结算配置非法：费率越界、生效两费率之和大于 1 或最低提现额为负。 */
    SETTLEMENT_CONFIG_INVALID(400,
            "SETTLEMENT_CONFIG_INVALID: 结算配置非法（费率需在 0~1 且佣金率+服务费率不超过 1）"),

    /** 平台面结算记录不存在（商家/提现/月结单/发票等）。 */
    SETTLEMENT_NOT_FOUND(404,
            "SETTLEMENT_NOT_FOUND: 结算记录或商家不存在"),

    /** 商家注册用户名已被占用（ums_merchant_user.username 全局唯一）。 */
    MERCHANT_USERNAME_TAKEN(409,
            "MERCHANT_USERNAME_TAKEN: 用户名已被注册");

    private final long code;
    private final String message;

    MerchantErrorCode(long code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public long getCode() {
        return code;
    }

    @Override
    public String getMessage() {
        return message;
    }
}
