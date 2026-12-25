package com.dev.mall.portal.payment.service;

import com.dev.mall.model.OmsOrder;
import com.dev.mall.portal.payment.service.AlipayCallbackVerifier;
import com.dev.mall.portal.payment.service.AlipayCallbackVerifier.Verdict;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 支付宝回调落地校验的分支覆盖。纯逻辑，不依赖中间件，mvn test 默认可跑。
 */
class AlipayCallbackGuardTest {

    private static final String APP_ID = "2021000123456789";

    private Map<String, String> params(String tradeStatus, String appId, String sellerId, String totalAmount) {
        Map<String, String> params = new HashMap<>();
        params.put("trade_status", tradeStatus);
        params.put("app_id", appId);
        params.put("seller_id", sellerId);
        params.put("total_amount", totalAmount);
        params.put("out_trade_no", "202609200101000009");
        return params;
    }

    private OmsOrder order(String payAmount) {
        OmsOrder order = new OmsOrder();
        order.setId(99L);
        order.setOrderSn("202609200101000009");
        order.setPayAmount(new BigDecimal(payAmount));
        return order;
    }

    private Verdict verify(Map<String, String> params, OmsOrder order) {
        return AlipayCallbackVerifier.verify(params, order, APP_ID, "2088777", true, false);
    }

    @Test
    void passesWhenEverythingMatches() {
        assertEquals(Verdict.PASS, verify(params("TRADE_SUCCESS", APP_ID, "any", "88.20"), order("88.20")));
    }

    @Test
    void amountCompareIgnoresTrailingZeros() {
        // 通道传 88.2 与订单 88.20 必须视为相等，用 compareTo 而不是 double/equals
        assertEquals(Verdict.PASS, verify(params("TRADE_SUCCESS", APP_ID, "any", "88.2"), order("88.20")));
    }

    @Test
    void rejectsNonSuccessTradeStatus() {
        assertEquals(Verdict.TRADE_NOT_SUCCESS, verify(params("WAIT_BUYER_PAY", APP_ID, "any", "88.20"), order("88.20")));
    }

    @Test
    void rejectsUnknownOrder() {
        assertEquals(Verdict.ORDER_NOT_FOUND, verify(params("TRADE_SUCCESS", APP_ID, "any", "88.20"), null));
    }

    @Test
    void rejectsForeignAppId() {
        assertEquals(Verdict.APP_ID_MISMATCH,
                verify(params("TRADE_SUCCESS", "2021000999999999", "any", "88.20"), order("88.20")));
    }

    @Test
    void rejectsAmountMismatchAndMissingAmount() {
        assertEquals(Verdict.AMOUNT_MISMATCH, verify(params("TRADE_SUCCESS", APP_ID, "any", "1.00"), order("88.20")));
        assertEquals(Verdict.AMOUNT_MISMATCH, verify(params("TRADE_SUCCESS", APP_ID, "any", "abc"), order("88.20")));
        assertEquals(Verdict.AMOUNT_MISSING, verify(params("TRADE_SUCCESS", APP_ID, "any", null), order("88.20")));
        OmsOrder orderWithoutPayAmount = new OmsOrder();
        orderWithoutPayAmount.setOrderSn("202609200101000009");
        assertEquals(Verdict.AMOUNT_MISSING, verify(params("TRADE_SUCCESS", APP_ID, "any", "88.20"), orderWithoutPayAmount));
    }

    @Test
    void sellerCheckIsOptIn() {
        // 关着时完全不比对
        Verdict ignored = AlipayCallbackVerifier.verify(params("TRADE_SUCCESS", APP_ID, "other", "88.20"),
                order("88.20"), APP_ID, "2088777", true, false);
        assertEquals(Verdict.PASS, ignored);
        // 打开后必须一致
        assertEquals(Verdict.SELLER_MISMATCH, AlipayCallbackVerifier.verify(params("TRADE_SUCCESS", APP_ID, "other", "88.20"),
                order("88.20"), APP_ID, "2088777", true, true));
        assertEquals(Verdict.SELLER_MISMATCH, AlipayCallbackVerifier.verify(params("TRADE_SUCCESS", APP_ID, null, "88.20"),
                order("88.20"), APP_ID, "2088777", true, true));
        assertEquals(Verdict.PASS, AlipayCallbackVerifier.verify(params("TRADE_SUCCESS", APP_ID, "2088777", "88.20"),
                order("88.20"), APP_ID, "2088777", true, true));
    }
}
