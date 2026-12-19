package com.dev.mall.common.util;

import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.exception.ApiException;

import java.math.BigDecimal;

/**
 * B-MT5 退款额度守卫：按明细行实付、子单商品实付、退货数量三个上界做纯计算校验。
 *
 * <p>调用方负责传入同一明细/同一子单已占用（已成功 + 处理中、排除已拒绝）的累计值；
 * 本类只做边界判定，失败统一抛 {@link MerchantErrorCode#RETURN_APPLY_OVER_REFUND}。
 */
public final class RefundQuotaGuard {

    private RefundQuotaGuard() {
    }

    /**
     * 校验本次退款金额是否同时落在明细行与子单剩余可退额度内。
     *
     * @param itemCap      明细行上限（单件实付 × 购买数量）
     * @param itemUsed     同明细已占用金额
     * @param subCap       子单商品实付上限
     * @param subUsed      同子单已占用金额
     * @param currentAmount 本次申请退款金额
     */
    public static void assertWithin(BigDecimal itemCap, BigDecimal itemUsed, BigDecimal subCap,
                                    BigDecimal subUsed, BigDecimal currentAmount) {
        if (currentAmount == null || currentAmount.signum() <= 0) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_OVER_REFUND);
        }
        if (exceeds(itemCap, itemUsed, currentAmount) || exceeds(subCap, subUsed, currentAmount)) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_OVER_REFUND);
        }
    }

    /**
     * 商品金额/含运费金额两个入参的守卫重载（B-MT9-2a）：明细上限只看商品金额，
     * 子单上限含本笔运费；退款执行前校验用，创建阶段仍用 5 参版本（运费恒 0）。
     */
    public static void assertWithin(BigDecimal itemCap, BigDecimal itemUsed, BigDecimal subCap,
                                    BigDecimal subUsed, BigDecimal currentItemAmount, BigDecimal currentSubAmount) {
        if (currentSubAmount == null || currentSubAmount.signum() <= 0) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_OVER_REFUND);
        }
        if (currentItemAmount == null || currentItemAmount.signum() < 0) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_OVER_REFUND);
        }
        if (exceeds(itemCap, itemUsed, currentItemAmount) || exceeds(subCap, subUsed, currentSubAmount)) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_OVER_REFUND);
        }
    }

    /** 校验累计退货数量不超过购买数量，且本次数量为正。 */
    public static void assertQuantityWithin(int purchasedQty, int usedQty, int currentQty) {
        if (currentQty <= 0 || usedQty < 0 || purchasedQty <= 0 || usedQty + currentQty > purchasedQty) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_OVER_REFUND);
        }
    }

    private static boolean exceeds(BigDecimal cap, BigDecimal used, BigDecimal current) {
        BigDecimal safeCap = cap == null ? BigDecimal.ZERO : cap;
        BigDecimal safeUsed = used == null ? BigDecimal.ZERO : used;
        return safeUsed.add(current).compareTo(safeCap) > 0;
    }
}
