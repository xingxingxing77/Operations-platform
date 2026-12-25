package com.dev.mall.portal.payment.service;

import com.dev.mall.model.OmsOrder;

import java.math.BigDecimal;
import java.util.Map;

/**
 * 支付宝异步回调的落地校验（纯逻辑，不依赖 Spring 与网络，便于单测）。
 * 验签在调用方完成（需要 SDK 与公钥），这里只管「这笔钱确实属于这个订单、这个商户、这个应用」。
 */
public class AlipayCallbackVerifier {

    public enum Verdict {
        /** 校验通过，可以进入幂等置为已支付 */
        PASS,
        ORDER_NOT_FOUND,
        TRADE_NOT_SUCCESS,
        APP_ID_MISMATCH,
        SELLER_MISMATCH,
        AMOUNT_MISSING,
        AMOUNT_MISMATCH
    }

    private AlipayCallbackVerifier() {
    }

    public static Verdict verify(Map<String, String> params, OmsOrder order, String expectAppId,
                                 String expectSellerId, boolean checkAppId, boolean checkSellerId) {
        if (!"TRADE_SUCCESS".equals(params.get("trade_status"))) {
            return Verdict.TRADE_NOT_SUCCESS;
        }
        if (order == null) {
            return Verdict.ORDER_NOT_FOUND;
        }
        if (checkAppId && expectAppId != null && !expectAppId.equals(params.get("app_id"))) {
            return Verdict.APP_ID_MISMATCH;
        }
        if (checkSellerId && expectSellerId != null && !expectSellerId.isBlank()) {
            String sellerId = params.get("seller_id");
            if (sellerId == null || !expectSellerId.equals(sellerId)) {
                return Verdict.SELLER_MISMATCH;
            }
        }
        String totalAmount = params.get("total_amount");
        if (totalAmount == null || totalAmount.isBlank()) {
            return Verdict.AMOUNT_MISSING;
        }
        BigDecimal paid = order.getPayAmount();
        if (paid == null) {
            return Verdict.AMOUNT_MISSING;
        }
        try {
            if (new BigDecimal(totalAmount.trim()).compareTo(paid) != 0) {
                return Verdict.AMOUNT_MISMATCH;
            }
        } catch (NumberFormatException e) {
            return Verdict.AMOUNT_MISMATCH;
        }
        return Verdict.PASS;
    }
}
