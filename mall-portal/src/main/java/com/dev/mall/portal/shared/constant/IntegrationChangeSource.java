package com.dev.mall.portal.shared.constant;

/**
 * 积分明细的来源枚举（{@code ums_integration_change_history.source_type}）。
 *
 * <p>表列注释的原语义只有 0购物/1管理员修改；P4-2b 启用明细账后按真实调用方扩展，
 * {@code document/sql/mall.sql} 的列注释已同步加注。⛔ 新增来源值必须连着调用方与列注释一起改，
 * 不要先定值后找语义。
 */
public final class IntegrationChangeSource {

    /** 购物入账：支付成功按订单赠积分（支付成功副作用链，OmsPortalOrderServiceImpl）。 */
    public static final int SHOPPING = 0;

    /** 管理员修改：后台手工调分。当前后台没有任何积分修改口，占位保留原表语义。 */
    public static final int ADMIN = 1;

    /** 评价奖励：评价通过后按会员等级档位奖励成长值（纯成长值变动，积分明细账不记 0 积分行）。 */
    public static final int REVIEW_REWARD = 2;

    /** 退款冲销：退款成功把本单当初入账的积分按比例扣回（允许冲成负数）。 */
    public static final int REFUND_REVERSAL = 3;

    /** 期初建账：明细账启用前就存在的存量余额，一次性封账行（只由 P4-2b 的 DML 产生）。 */
    public static final int OPENING_BALANCE = 4;

    /** 退款退回抵扣积分：成功退款按累计退款比例把订单抵扣的积分退回会员（B-MT5）。 */
    public static final int REFUND_POINTS_RETURN = 5;

    private IntegrationChangeSource() {
    }
}
