package com.dev.mall.portal.service.impl;

import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.portal.dao.PortalProductDao;
import com.dev.mall.portal.domain.CartPromotionItem;
import com.dev.mall.portal.domain.PromotionProduct;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P-22-a：购物车里出现「算不出促销的行」时，只许降级那一行，不许把整页打成 HTTP 500。
 *
 * <p>一手起点是 09-26 PC 前端联调：往 {@code oms_cart_item} 插一条 {@code product_id} 对不上任何商品的行之后，
 * {@code GET /cart/list/promotion} 直接 500 —— 根因是 {@code OmsPromotionServiceImpl} 里
 * {@code getPromotionProductById} 查不到就回 null，紧接着 {@code promotionProduct.getPromotionType()} 解引用它。
 * 同族的还有「商品在、SKU 被删了」和「这行压根没带规格」两处。
 *
 * <p>零容器：促销计算只依赖 {@link PortalProductDao} 那一条查询，把它 stub 掉就能钉纯逻辑；
 * 真库往返在 IT 档另跑。
 */
class CartPromotionUnavailableTest {

    private final PortalProductDao productDao = mock(PortalProductDao.class);
    private final OmsPromotionServiceImpl service = new OmsPromotionServiceImpl();

    private List<CartPromotionItem> calc(List<OmsCartItem> cartItemList, List<PromotionProduct> products) {
        ReflectionTestUtils.setField(service, "portalProductDao", productDao);
        when(productDao.getPromotionProductList(anyList())).thenReturn(products);
        return service.calcCartPromotion(cartItemList);
    }

    private PromotionProduct product(long id, int promotionType, PmsSkuStock... skus) {
        PromotionProduct product = new PromotionProduct();
        product.setId(id);
        product.setPromotionType(promotionType);
        product.setSkuStockList(List.of(skus));
        return product;
    }

    private PmsSkuStock sku(long id, String price, String promotionPrice) {
        PmsSkuStock skuStock = new PmsSkuStock();
        skuStock.setId(id);
        skuStock.setPrice(new BigDecimal(price));
        skuStock.setPromotionPrice(new BigDecimal(promotionPrice));
        skuStock.setStock(10);
        skuStock.setLockStock(4);
        return skuStock;
    }

    /** 购物车行自带的快照：price 就是加入购物车那一刻存下的 {@code oms_cart_item.price}。 */
    private OmsCartItem item(long id, long productId, Long productSkuId, String snapshotPrice) {
        OmsCartItem cartItem = new OmsCartItem();
        cartItem.setId(id);
        cartItem.setProductId(productId);
        cartItem.setProductSkuId(productSkuId);
        cartItem.setQuantity(2);
        cartItem.setPrice(new BigDecimal(snapshotPrice));
        cartItem.setProductName("快照商品" + id);
        return cartItem;
    }

    /** 按购物车行 id 取结果：这个列表的顺序不是契约（前端按 id 渲染），别拿位置当判据。 */
    private CartPromotionItem rowOf(List<CartPromotionItem> items, long cartItemId) {
        return items.stream().filter(i -> Long.valueOf(cartItemId).equals(i.getId())).findFirst().orElseThrow();
    }

    private List<String> messagesOf(List<CartPromotionItem> items) {
        List<String> messages = new ArrayList<>();
        for (CartPromotionItem item : items) {
            messages.add(item.getPromotionMessage());
        }
        return messages;
    }

    @Test
    @DisplayName("P-22-a 判据①：悬空行不再 500，回的是「商品已失效」+ 购物车里的快照价，减价记 0")
    void danglingRowComesBackDegradedInsteadOfBlowingUpThePage() {
        List<CartPromotionItem> result = calc(List.of(item(1L, 999999L, 888888L, "199.00")), List.of());

        assertThat(result).as("这行必须还在列表里：静默丢掉会把购物车数量和结算数量弄成对不上").hasSize(1);
        CartPromotionItem broken = rowOf(result, 1L);
        assertThat(broken.getPromotionMessage()).isEqualTo("商品已失效");
        assertThat(broken.getPrice()).isEqualByComparingTo("199.00");
        assertThat(broken.getProductName()).isEqualTo("快照商品1");
        assertThat(broken.getReduceAmount()).isEqualByComparingTo("0");
        assertThat(broken.getRealStock()).as("查不到商品就别报库存，别编一个数").isNull();
    }

    @Test
    @DisplayName("P-22-a 判据②：一车坏行不许带走好行（混合形状）")
    void oneBrokenRowDoesNotTakeTheHealthyRowWithIt() {
        List<OmsCartItem> cartItemList = List.of(
                item(1L, 30L, 31L, "100.00"),
                item(2L, 999999L, 888888L, "199.00"));

        List<CartPromotionItem> result = calc(cartItemList, List.of(product(30L, 0, sku(31L, "100.00", "100.00"))));

        assertThat(result).hasSize(2);
        assertThat(messagesOf(result)).containsExactlyInAnyOrder("无优惠", "商品已失效");
        assertThat(rowOf(result, 2L).getPrice()).as("坏行的快照价不许被连带清零").isEqualByComparingTo("199.00");
    }

    @Test
    @DisplayName("P-22-a 判据③：只把「规格查不到」的那一行摘出去，同组另一行照算单品促销")
    void deletedSkuDegradesOnlyItsOwnRowWithinTheSameProductGroup() {
        List<OmsCartItem> cartItemList = List.of(
                item(1L, 30L, 31L, "100.00"),
                item(2L, 30L, 99L, "100.00"));

        List<CartPromotionItem> result = calc(cartItemList,
                List.of(product(30L, 1, sku(31L, "100.00", "80.00"))));

        assertThat(messagesOf(result)).containsExactlyInAnyOrder("单品促销", "规格已失效");
        CartPromotionItem promo = rowOf(result, 1L);
        assertThat(promo.getPromotionMessage()).isEqualTo("单品促销");
        assertThat(promo.getReduceAmount()).as("原价 100 − 促销价 80").isEqualByComparingTo("20.00");
        assertThat(promo.getPrice()).isEqualByComparingTo("100.00");
        assertThat(promo.getRealStock()).as("真实库存 = 库存 10 − 锁定 4").isEqualTo(6);
        assertThat(rowOf(result, 2L).getReduceAmount()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("P-22-a 判据④：没带规格的 SPU 级行在无优惠组里不许被误判成「失效」")
    void skulessItemStaysNormalWhenNothingNeedsSkuPrice() {
        List<CartPromotionItem> result = calc(List.of(item(1L, 30L, null, "100.00")),
                List.of(product(30L, 0)));

        assertThat(messagesOf(result)).containsExactly("无优惠");
        assertThat(result.get(0).getReduceAmount()).isEqualByComparingTo("0");
    }
}
