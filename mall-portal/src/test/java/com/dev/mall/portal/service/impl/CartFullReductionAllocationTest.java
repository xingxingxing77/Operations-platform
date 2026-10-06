package com.dev.mall.portal.service.impl;

import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.PmsProductFullReduction;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.portal.dao.PortalProductDao;
import com.dev.mall.portal.domain.CartPromotionItem;
import com.dev.mall.portal.domain.PromotionProduct;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/**
 * 回归网固化（批123 · `docs/testing.md` §6 网外表最后两条之一）：满减**分摊**那一处
 * `originalPrice.divide(totalAmount, 6, HALF_EVEN).multiply(reducePrice)`（`OmsPromotionServiceImpl.java:102`）。
 *
 * <p>🔴 为什么要有这类：这条链到 2026-10-02 只有 09-21 的 curl 黑盒读数（三件 649/699/649、满 1000 减 120
 * ⇒ Σ(reduceAmount×quantity) = 120.00；**改前 118.80**），一条断言都没进回归网。118.80 正是
 * 「除法 scale 不给 / 给 2，逐件先截断再乘」的必然结果（38.40 + 42.00 + 38.40）—— 变异记录：把 scale 从
 * 6 改回 2，本类判据①当场红（118.80 vs 120.00）。
 *
 * <p>形态：**真** {@code calcCartPromotion}（真分组 / 真选档 / 真分摊）+ 桩 {@code PortalProductDao}
 * （只替「促销商品从库里读回来」这一层）⇒ 零 Spring、零 DB、零 Docker。
 * ⚠️ 它钉的是**算得对不对**；HTTP 黑盒那条（下单后按订单行 `promotion_amount` 求和）仍未进网，见 `docs/testing.md` §6 末。
 */
class CartFullReductionAllocationTest {

    private static final long PRODUCT_ID = 28L;

    private final OmsPromotionServiceImpl service = new OmsPromotionServiceImpl();

    private void install(List<PromotionProduct> products) {
        PortalProductDao dao = Mockito.mock(PortalProductDao.class);
        when(dao.getPromotionProductList(anyList())).thenReturn(products);
        ReflectionTestUtils.setField(service, "portalProductDao", dao);
    }

    private OmsCartItem item(long skuId, int quantity) {
        OmsCartItem item = new OmsCartItem();
        item.setProductId(PRODUCT_ID);
        item.setProductSkuId(skuId);
        item.setQuantity(quantity);
        item.setProductName("满减分摊夹具商品");
        return item;
    }

    private PmsSkuStock sku(long id, String price) {
        PmsSkuStock sku = new PmsSkuStock();
        sku.setId(id);
        sku.setPrice(new BigDecimal(price));
        sku.setStock(100);
        sku.setLockStock(0);
        return sku;
    }

    private PmsProductFullReduction tier(String full, String reduce) {
        PmsProductFullReduction t = new PmsProductFullReduction();
        t.setFullPrice(new BigDecimal(full));
        t.setReducePrice(new BigDecimal(reduce));
        return t;
    }

    private PromotionProduct productWith(List<PmsSkuStock> skus, List<PmsProductFullReduction> tiers) {
        PromotionProduct product = new PromotionProduct();
        product.setId(PRODUCT_ID);
        product.setPromotionType(4);          // 满减
        product.setGiftPoint(0);
        product.setGiftGrowth(0);
        product.setDeleteStatus(0);
        product.setPublishStatus(1);
        product.setSkuStockList(skus);
        // 🔴 选档处会 `fullReductionList.sort(...)` **原地改表** ⇒ 必须是可变 List（`List.of` 会抛
        //    UnsupportedOperationException —— 本类第一枪就是这么红的，与 `CartFullReductionThresholdTest` 同因）。
        product.setProductFullReductionList(tiers);
        return product;
    }

    private List<PmsProductFullReduction> tiers(PmsProductFullReduction... items) {
        return new ArrayList<>(List.of(items));
    }

    private BigDecimal sumOf(List<CartPromotionItem> rows) {
        BigDecimal sum = BigDecimal.ZERO;
        for (CartPromotionItem row : rows) {
            sum = sum.add(row.getReduceAmount().multiply(new BigDecimal(row.getQuantity())));
        }
        return sum;
    }

    @Test
    @DisplayName("批123 判据①：三件 649/699/649（满 1000 减 120）⇒ Σ(reduceAmount×quantity)=120.00（不是 118.80）")
    void allocationSumEqualsTheTierAmount() {
        install(List.of(productWith(
                List.of(sku(9001L, "649.00"), sku(9002L, "699.00"), sku(9003L, "649.00")),
                tiers(tier("1000.00", "120.00"), tier("500.00", "50.00")))));

        List<CartPromotionItem> rows = service.calcCartPromotion(
                List.of(item(9001L, 1), item(9002L, 1), item(9003L, 1)));

        assertThat(rows).hasSize(3);
        assertThat(sumOf(rows).doubleValue())
                .as("6 位商分摊 ⇒ 合计 119.99988（残差 1.2e-4）；scale 给 2 的老写法这里是 118.80（少 1.20）")
                .isCloseTo(120.00, Offset.offset(0.001));
        assertThat(rows).as("三件都分摊到（不是只减第一件）")
                .allMatch(row -> row.getReduceAmount().compareTo(BigDecimal.ZERO) > 0);
        assertThat(rows).as("命中的是 1000 档，不是 500 档")
                .allSatisfy(row -> assertThat(row.getPromotionMessage())
                        .isEqualTo("满减优惠：满1000元，减120元"));   // 批218 P-38：文案剥尾零（原「满1000.00元，减120.00元」）
    }

    @Test
    @DisplayName("批123 判据②（阴性对照）：单件 199 够不着最低 500 档 ⇒ 逐件 0 + 文案「无优惠」，不进除法")
    void belowAllTiersGetsNoReduction() {
        install(List.of(productWith(
                List.of(sku(9001L, "199.00")),
                tiers(tier("1000.00", "120.00"), tier("500.00", "50.00")))));

        List<CartPromotionItem> rows = service.calcCartPromotion(List.of(item(9001L, 1)));

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getReduceAmount()).isEqualByComparingTo("0");
        assertThat(rows.get(0).getPromotionMessage()).isEqualTo("无优惠");
    }
}