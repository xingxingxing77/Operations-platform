package com.dev.mall.portal.marketing.dto;

import com.dev.mall.portal.marketing.service.impl.OmsPromotionServiceImpl;

import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.PmsProductFullReduction;
import com.dev.mall.model.PmsProductLadder;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.portal.product.dao.PortalProductDao;
import com.dev.mall.portal.order.dto.CartPromotionItem;
import com.dev.mall.portal.marketing.dto.PromotionProduct;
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
 * 购物车促销文案里金额不应原样带上数据库 DECIMAL 小数位的单元测试。
 *
 * <p>背景：真实前端页面曾渲染出 {@code 打折优惠：满2件，打8.00折}、{@code 满减优惠：满500.00元，减50.00元}
 * 这样的文案——金额的数值是对的，只是把 DECIMAL 的补零位原样写进了句子，数值与写法不是一回事。
 * 本类验证满减与打折文案对金额做"去尾零"处理。
 *
 * <p>测试形态与 {@code CartFullReductionAllocationTest} 相同：真实的 {@code calcCartPromotion}
 * （真分组、真选档、真分摊），只有 {@code PortalProductDao} 打桩，零 Spring、零数据库、零 Docker。
 * 保留有效小数位的两条测试防止"剥过头"：有意义的位数不许被改动。
 */
class PromotionMessageScaleTest {

    private static final long PRODUCT_ID = 28L;

    private final OmsPromotionServiceImpl service = new OmsPromotionServiceImpl();

    private void install(List<PromotionProduct> products) {
        PortalProductDao dao = Mockito.mock(PortalProductDao.class);
        when(dao.getPromotionProductList(anyList())).thenReturn(products);
        ReflectionTestUtils.setField(service, "portalProductDao", dao);
    }

    private OmsCartItem item(int quantity) {
        OmsCartItem item = new OmsCartItem();
        item.setProductId(PRODUCT_ID);
        item.setProductSkuId(9001L);
        item.setQuantity(quantity);
        item.setProductName("促销文案夹具商品");
        return item;
    }

    private PmsSkuStock sku(String price) {
        PmsSkuStock sku = new PmsSkuStock();
        sku.setId(9001L);
        sku.setPrice(new BigDecimal(price));
        sku.setStock(100);
        sku.setLockStock(0);
        return sku;
    }

    private PromotionProduct baseProduct(int promotionType) {
        PromotionProduct product = new PromotionProduct();
        product.setId(PRODUCT_ID);
        product.setPromotionType(promotionType);
        product.setGiftPoint(0);
        product.setGiftGrowth(0);
        product.setDeleteStatus(0);
        product.setPublishStatus(1);
        return product;
    }

    private PromotionProduct fullReduction(String skuPrice, String full, String reduce) {
        PromotionProduct product = baseProduct(4);
        product.setSkuStockList(List.of(sku(skuPrice)));
        PmsProductFullReduction tier = new PmsProductFullReduction();
        tier.setFullPrice(new BigDecimal(full));
        tier.setReducePrice(new BigDecimal(reduce));
        // 选档逻辑会对满减档位列表做 sort，会原地修改传入的 List，所以必须是可变 List（与 CartFullReductionAllocationTest 中的说明一致）
        product.setProductFullReductionList(new ArrayList<>(List.of(tier)));
        return product;
    }

    private PromotionProduct ladder(String skuPrice, int count, String discount) {
        PromotionProduct product = baseProduct(3);
        product.setSkuStockList(List.of(sku(skuPrice)));
        PmsProductLadder tier = new PmsProductLadder();
        tier.setCount(count);
        tier.setDiscount(new BigDecimal(discount));
        product.setProductLadderList(new ArrayList<>(List.of(tier)));
        return product;
    }

    private String messageOf(List<CartPromotionItem> rows) {
        assertThat(rows).hasSize(1);
        return rows.get(0).getPromotionMessage();
    }

    @Test
    @DisplayName("批218 判据①：满减 500.00/50.00 ⇒ 「满500元，减50元」（PC 活体原文的剥零形）")
    void fullReductionStripsTrailingZeros() {
        install(List.of(fullReduction("500.00", "500.00", "50.00")));

        assertThat(messageOf(service.calcCartPromotion(List.of(item(1)))))
                .isEqualTo("满减优惠：满500元，减50元");
    }

    @Test
    @DisplayName("批218 判据②（剥过头阴性对照）：1000.50/12.34 ⇒ 「满1000.5元，减12.34元」，有效位不动")
    void fullReductionKeepsMeaningfulDecimals() {
        install(List.of(fullReduction("1000.50", "1000.50", "12.34")));

        assertThat(messageOf(service.calcCartPromotion(List.of(item(1)))))
                .isEqualTo("满减优惠：满1000.5元，减12.34元");
    }

    @Test
    @DisplayName("批218 判据③：打折 2 件 0.80 ⇒ 「满2件，打8折」（PC 活体原文的剥零形）")
    void ladderStripsTrailingZeros() {
        install(List.of(ladder("100.00", 2, "0.80")));

        assertThat(messageOf(service.calcCartPromotion(List.of(item(2)))))
                .isEqualTo("打折优惠：满2件，打8折");
    }

    @Test
    @DisplayName("批218 判据④（剥过头阴性对照）：打折 3 件 0.75 ⇒ 「满3件，打7.5折」，小数折位保住")
    void ladderKeepsMeaningfulDecimals() {
        install(List.of(ladder("200.00", 3, "0.75")));

        assertThat(messageOf(service.calcCartPromotion(List.of(item(3)))))
                .isEqualTo("打折优惠：满3件，打7.5折");
    }
}
