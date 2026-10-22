package com.dev.mall.component;

import com.dev.mall.dto.AiMarketingConfirmRequest;
import com.dev.mall.dto.SmsCouponParam;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MarketingCouponBuilder} 的单元测试：把 AI 营销确认请求重建为可落库的券参数。
 *
 * <p>被保护的行为：
 * <ol>
 *   <li>每个字段都在服务端重新校验，不信任前端传入：越界一律拒绝；</li>
 *   <li>两类券各占一列：满减券写 {@code amount}、折扣券写 {@code discount}（单位"折"，范围 1.00~9.90），
 *       另一列必须为 NULL；折扣券不许被映射成 {@code type=1}（那是会员赠券的类型）；</li>
 *   <li>限定商品券（带 {@code scopeProductId}）仍被明确拒绝：需要额外的商品关系表，当前版本不支持。</li>
 * </ol>
 *
 * <p>另有一条防静默缺省：{@code publishCount}/{@code enableTime} 若漏设会静默落 NULL，
 * 因此断言它们非空，且 {@code enable_time} 等于服务端当前时间。
 */
class MarketingCouponBuilderTest {

    private static final Date NOW = new Date(1_700_000_000_000L);

    private static AiMarketingConfirmRequest request(String name, Integer kind, String amount,
                                                     String minPoint, Integer days,
                                                     Long scopeProductId, Integer publishCount) {
        return new AiMarketingConfirmRequest(name, kind,
                amount == null ? null : new BigDecimal(amount),
                null,
                minPoint == null ? null : new BigDecimal(minPoint),
                days, scopeProductId, publishCount);
    }

    private static AiMarketingConfirmRequest good() {
        return request("国庆满减券", 0, "50", "500", 3, null, 100);
    }

    @Test
    void buildsAFullCouponWithEveryFieldExplicitlySet() {
        SmsCouponParam param = MarketingCouponBuilder.build(good(), NOW);

        assertEquals("国庆满减券", param.getName());
        // type 是券的种类（0=全场赠券），不是满减/折扣的区分字段
        assertEquals(0, param.getType());
        assertEquals(0, param.getUseType());
        assertEquals(0, param.getPlatform());
        assertEquals(1, param.getPerLimit());
        assertEquals(new BigDecimal("50"), param.getAmount());
        assertEquals(new BigDecimal("500"), param.getMinPoint());
        // 防静默缺省：这两个字段漏设会静默落 NULL
        assertNotNull(param.getPublishCount(), "publishCount 不许为 null");
        assertNotNull(param.getEnableTime(), "enableTime 不许为 null");
        assertEquals(100, param.getPublishCount());
        assertEquals(100, param.getCount());
        // 时间窗由服务端计算：start = now、end = now + days 天
        assertEquals(NOW, param.getStartTime());
        assertEquals(NOW.getTime() + 3L * 24 * 60 * 60 * 1000, param.getEndTime().getTime());
        assertEquals(NOW, param.getEnableTime());
        // AI 建议的原始理由不落库：备注是服务端写死的固定文案
        assertEquals("AI 营销建议（运营确认后落库）", param.getNote());
    }

    @Test
    void minPointDefaultsToZeroWhenOmitted() {
        SmsCouponParam param = MarketingCouponBuilder.build(request("无门槛券", 0, "10", null, 7, null, 10), NOW);

        assertEquals(0, BigDecimal.ZERO.compareTo(param.getMinPoint()));
    }

    @Test
    void discountCouponCarriesPercentAndLeavesAmountNull() {
        // kind=1（折扣券）：8.50 表示八五折，在 1.00~9.90 界内
        AiMarketingConfirmRequest req = new AiMarketingConfirmRequest("八五折券", 1, null,
                new BigDecimal("8.50"), new BigDecimal("0"), 7, null, 10);

        SmsCouponParam param = MarketingCouponBuilder.build(req, NOW);

        assertEquals(0, new BigDecimal("8.50").compareTo(param.getDiscount()), "percent 原样进 discount（单位：折）");
        assertNull(param.getAmount(), "🔴 折扣券的 amount 必须是 NULL（NULL 才是「非满减券」的判据）");
        assertEquals(0, param.getType(), "⛔ 折扣不许写成 type=1（那是「会员赠券」）");
        assertEquals(0, param.getUseType());
    }

    @Test
    void discountBoundsAreCheckedOnBothSides() {
        // 边界内：1.00（不打折）与 9.90（一折）都要放行
        assertEquals(0, new BigDecimal("1.00").compareTo(
                MarketingCouponBuilder.build(discount("1.00"), NOW).getDiscount()));
        assertEquals(0, new BigDecimal("9.90").compareTo(
                MarketingCouponBuilder.build(discount("9.90"), NOW).getDiscount()));

        // 边界外：两侧各取一条；若只校一侧，另一半就能随便传
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(discount("0.99"), NOW)).getMessage().contains("percent"),
                "0.99 必须被拒，且报错要点名 percent");
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(discount("9.91"), NOW)).getMessage().contains("percent"),
                "9.91 必须被拒");
        // 漏填 percent（amount 给了也不算数 —— 折扣券不看 amount）
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("折扣券", 1, "50", "0", 7, null, 10), NOW))
                .getMessage().contains("percent"),
                "kind=1 但没给 percent ⇒ 必须拒（⛔ 不许拿 amount 顶上）");
    }

    private static AiMarketingConfirmRequest discount(String percent) {
        return new AiMarketingConfirmRequest("折扣券", 1, null, new BigDecimal(percent),
                new BigDecimal("0"), 7, null, 10);
    }

    @Test
    void scopedProductCouponIsStillRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("限定商品券", 0, "50", "0", 7, 26L, 10), NOW));

        assertTrue(e.getMessage().contains("全场通用"), e.getMessage());
    }

    @Test
    void unknownKindIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("怪券", 2, "10", "0", 7, null, 10), NOW));
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("缺形态", null, "10", "0", 7, null, 10), NOW));
    }

    @Test
    void scopedProductIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("限定商品券", 0, "10", "0", 7, 26L, 10), NOW));

        assertTrue(e.getMessage().contains("全场通用"), e.getMessage());
    }

    @Test
    void everyNumericFieldIsRangeChecked() {
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("券", 0, null, "0", 7, null, 10), NOW), "amount 必填");
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("券", 0, "0", "0", 7, null, 10), NOW), "amount 下界");
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("券", 0, "10001", "0", 7, null, 10), NOW), "amount 上界");
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("券", 0, "10", "-1", 7, null, 10), NOW), "minPoint 下界");
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("券", 0, "10", "1000001", 7, null, 10), NOW), "minPoint 上界");
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("券", 0, "10", "0", 0, null, 10), NOW), "days 下界");
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("券", 0, "10", "0", 366, null, 10), NOW), "days 上界");
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("券", 0, "10", "0", 7, null, 0), NOW), "publishCount 下界");
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("券", 0, "10", "0", 7, null, 1_000_001), NOW), "publishCount 上界");
    }

    @Test
    void nameIsSanitizedAndCappedAndBlankIsRejected() {
        SmsCouponParam param = MarketingCouponBuilder.build(
                request("满减券<script>alert(1)</script>", 0, "10", "0", 7, null, 10), NOW);
        assertTrue(!param.getName().contains("<") && !param.getName().contains(">") && !param.getName().contains("/"),
                "尖括号与斜杠要被削掉，实际 " + param.getName());

        SmsCouponParam capped = MarketingCouponBuilder.build(
                request("券".repeat(50), 0, "10", "0", 7, null, 10), NOW);
        assertEquals(32, capped.getName().length(), "券名截到 32");

        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request("  <>  ", 0, "10", "0", 7, null, 10), NOW), "削完为空要拒");
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(request(null, 0, "10", "0", 7, null, 10), NOW), "名字必填");
        assertThrows(IllegalArgumentException.class,
                () -> MarketingCouponBuilder.build(null, NOW), "请求体不能为 null");
    }
}
