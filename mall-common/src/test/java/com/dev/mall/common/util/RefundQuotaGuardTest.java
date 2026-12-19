package com.dev.mall.common.util;

import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.exception.ApiException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B-MT5 T07/T08：售后累计额度守卫（单项实付、子单商品实付、退货数量三个上界）。
 */
class RefundQuotaGuardTest {

    private static BigDecimal d(String s) {
        return new BigDecimal(s);
    }

    @Test
    void exactBoundaryPassesForItemAndSubOrder() {
        assertThatCode(() -> RefundQuotaGuard.assertWithin(
                d("30.00"), d("0.00"), d("50.00"), d("30.00"), d("20.00")))
                .doesNotThrowAnyException();
    }

    @Test
    void overItemCapIsRejected() {
        assertThatThrownBy(() -> RefundQuotaGuard.assertWithin(
                d("30.00"), d("20.00"), d("100.00"), d("20.00"), d("11.00")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getErrorCode())
                        .isEqualTo(MerchantErrorCode.RETURN_APPLY_OVER_REFUND))
                .hasMessageContaining("RETURN_APPLY_OVER_REFUND");
    }

    @Test
    void overSubOrderCapIsRejectedEvenWhenItemCapAllows() {
        assertThatThrownBy(() -> RefundQuotaGuard.assertWithin(
                d("100.00"), d("0.00"), d("50.00"), d("45.00"), d("10.00")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getErrorCode())
                        .isEqualTo(MerchantErrorCode.RETURN_APPLY_OVER_REFUND));
    }

    @Test
    void zeroCurrentAmountIsRejected() {
        assertThatThrownBy(() -> RefundQuotaGuard.assertWithin(
                d("30.00"), d("0.00"), d("30.00"), d("0.00"), d("0.00")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getErrorCode())
                        .isEqualTo(MerchantErrorCode.RETURN_APPLY_OVER_REFUND));
    }

    @Test
    void quantityBoundaryAndOverflow() {
        assertThatCode(() -> RefundQuotaGuard.assertQuantityWithin(2, 1, 1))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> RefundQuotaGuard.assertQuantityWithin(2, 1, 2))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getErrorCode())
                        .isEqualTo(MerchantErrorCode.RETURN_APPLY_OVER_REFUND));
        assertThatThrownBy(() -> RefundQuotaGuard.assertQuantityWithin(2, 0, 0))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void freightOverloadSeparatesItemGoodsAmountFromSubOrderAmount() {
        // 明细 20 商品 + 5 运费：明细上限只看商品 20；子单上限含运费 55
        assertThatCode(() -> RefundQuotaGuard.assertWithin(
                d("30.00"), d("0.00"), d("55.00"), d("30.00"), d("20.00"), d("25.00")))
                .doesNotThrowAnyException();
        // 明细商品金额超 30 拒绝
        assertThatThrownBy(() -> RefundQuotaGuard.assertWithin(
                d("30.00"), d("0.00"), d("55.00"), d("30.00"), d("31.00"), d("25.00")))
                .isInstanceOf(ApiException.class);
        // 子单含运费超上限拒绝
        assertThatThrownBy(() -> RefundQuotaGuard.assertWithin(
                d("30.00"), d("0.00"), d("55.00"), d("30.00"), d("20.00"), d("26.00")))
                .isInstanceOf(ApiException.class);
        // 商品金额为负拒绝
        assertThatThrownBy(() -> RefundQuotaGuard.assertWithin(
                d("30.00"), d("0.00"), d("55.00"), d("30.00"), d("-1.00"), d("25.00")))
                .isInstanceOf(ApiException.class);
    }
}
