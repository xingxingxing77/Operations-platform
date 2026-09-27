package com.dev.mall.portal.service.impl;

import com.dev.mall.model.PmsProductFullReduction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P-30 同族（批38）：满减**选档**那一处也曾用 `.subtract(...).intValue()` 截小数。
 *
 * <p>两处各有毛病：① 判"够不够这档" —— 差不到 1 元也算够；② 排序比大小 —— 两档相差不足 1 元被截成"相等"，
 * 排序不动 ⇒ 下游"取第一个满足的档"按插入顺序取到<b>低档</b>，用户少减钱。
 *
 * <p>⚪ 现网可达性（照实说）：09-27 只读现证 96 个 sku 价、20 个商品价、36 档 `full_price` **全是整数**
 * ⇒ 整数减整数不产生小数，**今天这条改完没有任何一档、任何一件商品的实付变化**。
 * 这是潜在修正不是现网缺陷：后台把价格或档位填成两位小数是合法输入（券那边就有 `min_point` 带小数的可能），
 * 一旦带小数，误判面就是"档下方不足 1 元"那一整段。⇒ 判据用带小数的夹具，钉的是代码不是数据。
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
