package com.dev.mall.portal.marketing.service.impl;

import com.dev.mall.model.PmsProductFullReduction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 满减选档逻辑的回归测试：{@code getProductFullReduction} 曾经用 {@code .subtract(...).intValue()} 截掉小数。
 *
 * <p>截小数会带来两处错误：① 判断"够不够这一档"时，差额不足 1 元也算够；② 按档位金额排序时，
 * 两档相差不足 1 元被截成"相等"，稳定排序不调整顺序 ⇒ 下游"取第一个满足的档"按插入顺序取到<b>低档</b>，用户少减钱。
 *
 * <p>关于现网影响：就现有数据而言，sku 价、商品价以及各档 {@code full_price} 都是整数，
 * 整数相减不产生小数，因此修正后不会改变任何一档或任何商品的实付金额。
 * 这是潜在修正而非现网缺陷：后台把价格或档位填成两位小数是合法输入（优惠券侧的 {@code min_point} 就允许小数），
 * 一旦带小数，误判范围就是"档位下方不足 1 元"那一整段。因此用带小数的夹具，验证的是代码而非数据。
 */
class CartFullReductionThresholdTest {

    private final OmsPromotionServiceImpl service = new OmsPromotionServiceImpl();

    private PmsProductFullReduction tier(String full, String reduce) {
        PmsProductFullReduction t = new PmsProductFullReduction();
        t.setFullPrice(new BigDecimal(full));
        t.setReducePrice(new BigDecimal(reduce));
        return t;
    }

    private String picked(String total, List<PmsProductFullReduction> tiers) {
        Object got = ReflectionTestUtils.invokeMethod(service, "getProductFullReduction", new BigDecimal(total), tiers);
        return got == null ? null : String.valueOf(((PmsProductFullReduction) got).getReducePrice());
    }

    @Test
    @DisplayName("批38 判据①：差 5 毛不算满足该档（老写法 (199.50−200).intValue()=0 ⇒ 会命中）")
    void halfYuanShortDoesNotReachTier() {
        assertThat(picked("199.50", new ArrayList<>(List.of(tier("200.00", "20.00")))))
                .as("选不到档 ⇒ 上层走 handleNoReduce，实付不该被减 20").isNull();
    }

    @Test
    @DisplayName("批38 判据②：恰好等于档位金额算满足（>= 那侧不许改成 >）")
    void exactlyAtTierIsPicked() {
        assertThat(picked("200.00", new ArrayList<>(List.of(tier("200.00", "20.00"))))).isEqualTo("20.00");
    }

    @Test
    @DisplayName("批38 判据③：两档相差不足 1 元时按**逐值**从高到低选（老 comparator 截成相等 ⇒ 排序不动 ⇒ 选到低档）")
    void nearEqualTiersSortByValueNotByTruncatedInt() {
        // 插入顺序刻意是"低档在前"：老写法比出来是 0（相等）⇒ 稳定排序不动 ⇒ 循环先命中 100.00 那档（减 20）
        List<PmsProductFullReduction> tiers = new ArrayList<>(List.of(tier("100.00", "20.00"), tier("100.90", "25.00")));

        assertThat(picked("100.90", tiers)).as("总价够得上 100.90 那档就该拿 25，不是 20").isEqualTo("25.00");
    }

    @Test
    @DisplayName("批38 判据④：整数档位的老行为不许漂（现网 36 档全是整数，这条钉住「改法只修小数、不动整数」）")
    void integerTiersBehaveExactlyAsBefore() {
        List<PmsProductFullReduction> tiers = new ArrayList<>(List.of(
                tier("500.00", "50.00"), tier("1000.00", "120.00"), tier("0.00", "0.00")));

        assertThat(picked("649.00", tiers)).as("商品 28 一行 649 ⇒ 命中 500 档减 50").isEqualTo("50.00");
        assertThat(picked("999.00", tiers)).as("999 够 500 不够 1000").isEqualTo("50.00");
        assertThat(picked("1000.00", tiers)).isEqualTo("120.00");
        assertThat(picked("0.00", tiers)).as("只有 0 档满足 ⇒ 取它（减 0，等价于无优惠）").isEqualTo("0.00");
    }
}
