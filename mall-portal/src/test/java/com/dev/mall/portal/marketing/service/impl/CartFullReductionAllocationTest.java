package com.dev.mall.portal.marketing.service.impl;

import com.dev.mall.portal.marketing.service.impl.OmsPromotionServiceImpl;

import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.PmsProductFullReduction;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.portal.product.dao.PortalProductDao;
import com.dev.mall.portal.order.dto.CartPromotionItem;
import com.dev.mall.portal.marketing.dto.PromotionProduct;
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
 * 满减金额分摊逻辑的单元测试，覆盖 {@code OmsPromotionServiceImpl} 中
 * {@code originalPrice.divide(totalAmount, 6, HALF_EVEN).multiply(reducePrice)} 这一段。
 *
 * <p>背景：分摊结果此前只靠手工黑盒检查，没有回归断言。除法 scale 缺省或只给 2 时，
 * 每件商品的分摊金额会先被截断再相乘，合计比满减档金额少（118.80 而非 120.00）；
 * 本类用真实计算验证合计恰好等于档位金额。作为灵敏度验证，把除法 scale 从 6 改回 2，
 * 第一条测试会立刻失败（118.80 对 120.00）。
 *
 * <p>测试形态：真实的 {@code calcCartPromotion}（真分组、真选档、真分摊），只有
 * {@code PortalProductDao} 打桩（替掉"促销商品从库里读回来"那一层），零 Spring、零数据库、零 Docker。
 * 本类只验证金额算得对不对；走 HTTP 接口的端到端校验不在本类范围。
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
        // 选档时会调用 fullReductionList.sort(...)，它原地修改传入的列表，所以这里必须给可变 List；
        // 换成 List.of 这种不可变列表会在排序时抛 UnsupportedOperationException。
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
                        .isEqualTo("满减优惠：满1000元，减120元"));   // 文案会去掉金额的小数补零，旧写法是「满1000.00元，减120.00元」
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
