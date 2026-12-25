package com.dev.mall.admin.merchant.settlement.service;

import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementCalculator;

import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementCalculator.RefundLine;
import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementCalculator.ReversalResult;
import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementCalculator.SettlementResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B-MT9-2b 结算计算器：三店混购示例、运费不含在计佣基数、服务费封顶、累计目标冲减与 delta 上下限。
 */
class MerchantSettlementCalculatorTest {

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    @Test
    @DisplayName("三店混购示例（费率 5%/2%）：A 结算 181.25、B 76.33、C 137.44；A 部分退冲减 88.35")
    void threeStoreWorkedExample() {
        SettlementResult a = MerchantSettlementCalculator.settle(d("200.00"), d("10.00"), d("4.55"),
                List.of(), d("0.0500"), d("0.0200"));
        assertThat(a.remainingGross()).isEqualByComparingTo("194.55");
        assertThat(a.remainingGoodsBase()).isEqualByComparingTo("190.00");
        assertThat(a.commission()).isEqualByComparingTo("9.50");
        assertThat(a.serviceFee()).isEqualByComparingTo("3.80");
        assertThat(a.settledNet()).isEqualByComparingTo("181.25");

        ReversalResult partial = MerchantSettlementCalculator.reverse(a.commission(), a.serviceFee(),
                d("0.00"), d("0.00"), d("95.00"), d("0.0500"), d("0.0200"), d("95.00"));
        assertThat(partial.deltaCommission()).isEqualByComparingTo("4.75");
        assertThat(partial.deltaServiceFee()).isEqualByComparingTo("1.90");
        assertThat(partial.netReversal()).isEqualByComparingTo("88.35");
        assertThat(a.settledNet().subtract(partial.netReversal())).isEqualByComparingTo("92.90");

        SettlementResult b = MerchantSettlementCalculator.settle(d("80.00"), d("0.00"), d("1.93"),
                List.of(), d("0.0500"), d("0.0200"));
        assertThat(b.remainingGoodsBase()).isEqualByComparingTo("80.00");
        assertThat(b.commission()).isEqualByComparingTo("4.00");
        assertThat(b.serviceFee()).isEqualByComparingTo("1.60");
        assertThat(b.settledNet()).isEqualByComparingTo("76.33");

        SettlementResult c = MerchantSettlementCalculator.settle(d("150.00"), d("6.00"), d("3.52"),
                List.of(), d("0.0500"), d("0.0200"));
        assertThat(c.remainingGoodsBase()).isEqualByComparingTo("144.00");
        assertThat(c.commission()).isEqualByComparingTo("7.20");
        assertThat(c.serviceFee()).isEqualByComparingTo("2.88");
        assertThat(c.settledNet()).isEqualByComparingTo("137.44");

        assertThat(a.settledNet().subtract(partial.netReversal()).add(b.settledNet()).add(c.settledNet()))
                .isEqualByComparingTo("306.67");
    }

    @Test
    @DisplayName("服务费封顶：0.01 元基数 + 两费率各 50% 时佣金 0.01、服务费 0、净额 0，不为负")
    void roundingCapPreventsNegativeNet() {
        SettlementResult r = MerchantSettlementCalculator.settle(d("0.01"), d("0.00"), d("0.00"),
                List.of(), d("0.5000"), d("0.5000"));
        assertThat(r.commission()).isEqualByComparingTo("0.01");
        assertThat(r.serviceFee()).isEqualByComparingTo("0.00");
        assertThat(r.settledNet()).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("结算前已成功退款：全退且含运费时 remainingGross=0；部分退减少计佣基数")
    void preSettlementRefundsNetOut() {
        // 全退：商品 50 + 运费 5 = 55
        List<RefundLine> full = List.of(
                new RefundLine(d("30.00"), d("0.00"), d("0.00"), d("30.00")),
                new RefundLine(d("25.00"), d("0.00"), d("5.00"), d("20.00")));
        SettlementResult r = MerchantSettlementCalculator.settle(d("50.00"), d("0.00"), d("5.00"),
                full, d("0.0500"), d("0.0200"));
        assertThat(r.remainingGross()).isEqualByComparingTo("0.00");
        assertThat(r.remainingGoodsBase()).isEqualByComparingTo("0.00");
        assertThat(r.commission()).isEqualByComparingTo("0.00");
        assertThat(r.serviceFee()).isEqualByComparingTo("0.00");
        assertThat(r.settledNet()).isEqualByComparingTo("0.00");

        // 部分退：退 1 件 30（商品基数 30），剩余基数 20
        SettlementResult partial = MerchantSettlementCalculator.settle(d("50.00"), d("0.00"), d("5.00"),
                List.of(new RefundLine(d("30.00"), d("0.00"), d("0.00"), d("30.00"))), d("0.0500"), d("0.0200"));
        assertThat(partial.remainingGross()).isEqualByComparingTo("25.00");
        assertThat(partial.remainingGoodsBase()).isEqualByComparingTo("20.00");
        assertThat(partial.commission()).isEqualByComparingTo("1.00");
        assertThat(partial.serviceFee()).isEqualByComparingTo("0.40");
        assertThat(partial.settledNet()).isEqualByComparingTo("23.60");
    }

    @Test
    @DisplayName("全退含运费：第二次冲减用累计商品基数 190 得到 target 9.50/3.80，净冲减 92.90")
    void secondReversalCumulativeTarget() {
        ReversalResult second = MerchantSettlementCalculator.reverse(d("9.50"), d("3.80"),
                d("4.75"), d("1.90"), d("190.00"), d("0.0500"), d("0.0200"), d("99.55"));
        assertThat(second.deltaCommission()).isEqualByComparingTo("4.75");
        assertThat(second.deltaServiceFee()).isEqualByComparingTo("1.90");
        assertThat(second.netReversal()).isEqualByComparingTo("92.90");
    }

    @Test
    @DisplayName("delta 下限 0 与上限 gross：已冲超过目标不倒扣；目标大于 gross 时净冲减不为负")
    void deltaFloorAndCap() {
        ReversalResult floor = MerchantSettlementCalculator.reverse(d("9.50"), d("3.80"),
                d("9.50"), d("3.80"), d("95.00"), d("0.0500"), d("0.0200"), d("95.00"));
        assertThat(floor.deltaCommission()).isEqualByComparingTo("0.00");
        assertThat(floor.deltaServiceFee()).isEqualByComparingTo("0.00");
        assertThat(floor.netReversal()).isEqualByComparingTo("95.00");

        ReversalResult cap = MerchantSettlementCalculator.reverse(d("9.50"), d("3.80"),
                d("0.00"), d("0.00"), d("95.00"), d("0.0500"), d("0.0200"), d("1.00"));
        assertThat(cap.deltaCommission()).isEqualByComparingTo("1.00");
        assertThat(cap.deltaServiceFee()).isEqualByComparingTo("0.00");
        assertThat(cap.netReversal()).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("脏数据：剩余应得/商品基数为负抛 IllegalArgumentException")
    void negativeRemainingRejected() {
        assertThatThrownBy(() -> MerchantSettlementCalculator.settle(d("50.00"), d("0.00"), d("0.00"),
                List.of(new RefundLine(d("60.00"), d("0.00"), d("0.00"), d("60.00"))),
                d("0.05"), d("0.02")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
