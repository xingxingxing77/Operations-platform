package com.dev.mall.portal.order.dto;

import com.dev.mall.portal.marketing.service.impl.OmsPromotionServiceImpl;

import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.portal.product.dao.PortalProductDao;
import com.dev.mall.portal.order.dto.CartItemAvailability;
import com.dev.mall.portal.order.dto.CartPromotionItem;
import com.dev.mall.portal.marketing.dto.PromotionProduct;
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
 * 购物车促销计算对「算不出促销的行」的容错：只降级出问题的那一行，绝不让 {@code GET /cart/list/promotion}
 * 整页报 500。
 *
 * <p>背景：{@code OmsPromotionServiceImpl} 里 {@code getPromotionProductById} 查不到商品会返回 null，
 * 紧接着的 {@code promotionProduct.getPromotionType()} 会解引用它——只要购物车混进一条
 * {@code product_id} 对不上任何商品的行（例如 {@code oms_cart_item} 里的脏数据），整个接口就 500。
 * 同类的坏行还有两种：商品还在但 SKU 已被删、购物车行压根没带规格（SPU 级商品）。
 *
 * <p>被钉住的行为分两层。降级层：坏行必须留在返回列表里（静默丢行会让购物车数量与结算数量对不上），
 * 回填购物车快照价、促销减价记 0。标注层：{@code availability} 枚举回答「为什么不行」——
 * 可用 / 商品不可用（后台删除优先于下架）/ 规格不可用 / 库存不足；正常行必须仍是 AVAILABLE；
 * 金额与促销文案不因打标签而改变；状态列读不到（null）时按可用处理，null 不是失效的证据；
 * 数量刚好等于真实库存不算库存不足（比较符必须是 &lt; 而不是 &lt;=）。
 *
 * <p>纯单元测试：促销计算只依赖 {@link PortalProductDao} 一条查询，stub 掉它即可覆盖纯逻辑；
 * 走真库的链路由集成测试另行覆盖。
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

    /** 按购物车行 id 取结果：返回列表的顺序不是契约（前端按 id 渲染），断言不要依赖位置。 */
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
        assertThat(result.get(0).getAvailability()).as("批31 那句「别给人家扣失效帽子」现在有了机器可查的落点").isEqualTo(CartItemAvailability.AVAILABLE);
    }

    /* ────────────────────────────── availability 三态标注相关的用例 ────────────────────────────── */

    private PromotionProduct product(long id, int promotionType, Integer publishStatus, Integer deleteStatus, PmsSkuStock... skus) {
        PromotionProduct product = product(id, promotionType, skus);
        product.setPublishStatus(publishStatus);
        product.setDeleteStatus(deleteStatus);
        return product;
    }

    private List<CartItemAvailability> statesOf(List<CartPromotionItem> items) {
        List<CartItemAvailability> states = new ArrayList<>();
        for (CartPromotionItem item : items) {
            states.add(item.getAvailability());
        }
        return states;
    }

    @Test
    @DisplayName("P-22-b 判据①：三态各归各位，且好行仍是 AVAILABLE（分区靠这枚枚举，不靠 promotionMessage 猜）")
    void threeKindsOfUnusableRowGetTheirOwnState() {
        OmsCartItem tooMany = item(5L, 30L, 31L, "100.00");
        tooMany.setQuantity(999); // 真实库存只有 10−4=6 ⇒ 库存不足

        List<CartPromotionItem> result = calc(List.of(
                item(1L, 30L, 31L, "100.00"),      // 好行
                item(2L, 999999L, 888888L, "199.00"), // 商品查不到
                tooMany),
                List.of(
                        product(30L, 1, 1, 0, sku(31L, "100.00", "80.00")),
                        product(50L, 0, 0, 0, sku(51L, "60.00", "60.00")),  // 已下架
                        product(60L, 1, 1, 1, sku(61L, "70.00", "70.00")))); // 后台已删除

        assertThat(statesOf(result)).containsExactlyInAnyOrder(
                CartItemAvailability.AVAILABLE, CartItemAvailability.PRODUCT_GONE, CartItemAvailability.STOCK_SHORT);
        assertThat(rowOf(result, 1L).getAvailability()).isEqualTo(CartItemAvailability.AVAILABLE);
        assertThat(rowOf(result, 1L).getReduceAmount()).as("好行照算单品促销：原价 100 − 促销价 80").isEqualByComparingTo("20.00");
        assertThat(rowOf(result, 2L).getAvailability()).isEqualTo(CartItemAvailability.PRODUCT_GONE);
    }

    @Test
    @DisplayName("P-22-b 判据②：已下架的行落到 OFF_SHELF，且批31 的金额一字不改（标签只是标签）")
    void offShelfRowIsLabelledWithoutTouchingItsMoney() {
        List<CartPromotionItem> result = calc(List.of(item(1L, 30L, 31L, "100.00")),
                List.of(product(30L, 1, 0, 0, sku(31L, "100.00", "80.00"))));

        CartPromotionItem row = rowOf(result, 1L);
        assertThat(row.getAvailability()).isEqualTo(CartItemAvailability.PRODUCT_OFF_SHELF);
        assertThat(row.getPromotionMessage()).as("促销文案照旧 —— 分区看 availability，不看它").isEqualTo("单品促销");
        assertThat(row.getReduceAmount()).isEqualByComparingTo("20.00");
        assertThat(row.getRealStock()).isEqualTo(6);
    }

    @Test
    @DisplayName("P-22-b 判据③：后台删除（delete_status=1）算「商品不可用」，且优先级高于下架")
    void softDeletedProductIsGoneNotMerelyOffShelf() {
        List<CartPromotionItem> result = calc(List.of(item(1L, 30L, 31L, "100.00"), item(2L, 30L, 32L, "100.00")),
                List.of(product(30L, 1, 0, 1, sku(31L, "100.00", "80.00"), sku(32L, "100.00", "80.00"))));

        assertThat(statesOf(result)).containsExactly(CartItemAvailability.PRODUCT_GONE, CartItemAvailability.PRODUCT_GONE);
    }

    @Test
    @DisplayName("P-22-b 判据④：规格被删的那一行判 SKU_GONE，同组另一行仍是 AVAILABLE")
    void missingSkuIsLabelledPerRowNotPerGroup() {
        List<CartPromotionItem> result = calc(List.of(item(1L, 30L, 31L, "100.00"), item(2L, 30L, 99L, "100.00")),
                List.of(product(30L, 1, 1, 0, sku(31L, "100.00", "80.00"))));

        assertThat(rowOf(result, 2L).getAvailability()).isEqualTo(CartItemAvailability.SKU_GONE);
        assertThat(rowOf(result, 1L).getAvailability()).isEqualTo(CartItemAvailability.AVAILABLE);
        assertThat(rowOf(result, 2L).getPromotionMessage()).as("批31 的降级文案与这枚标签必须指同一件事").isEqualTo("规格已失效");
    }

    @Test
    @DisplayName("P-22-b 判据⑤：状态列读不到（null）时宁可回 AVAILABLE —— null 不是证据，是「没证据」")
    void unknownStatusColumnsMustNotBeReadAsUnusable() {
        List<CartPromotionItem> result = calc(List.of(item(1L, 30L, 31L, "100.00")),
                List.of(product(30L, 1, (Integer) null, (Integer) null, sku(31L, "100.00", "80.00"))));

        assertThat(rowOf(result, 1L).getAvailability()).isEqualTo(CartItemAvailability.AVAILABLE);
    }

    @Test
    @DisplayName("P-22-b 判据⑥：降级行不许凭空消失（批31 那条老约束在有新标签之后仍然成立）")
    void labelledRowsAreStillAllInTheList() {
        List<CartPromotionItem> result = calc(List.of(
                item(1L, 999999L, 888888L, "199.00"),
                item(2L, 30L, 99L, "100.00"),
                item(3L, 30L, 31L, "100.00")),
                List.of(product(30L, 1, 1, 0, sku(31L, "100.00", "80.00"))));

        assertThat(result).as("三行进三行出：静默丢掉会把「500」换成「购物车数量和结算数量对不上」").hasSize(3);
        assertThat(statesOf(result)).containsExactlyInAnyOrder(
                CartItemAvailability.PRODUCT_GONE, CartItemAvailability.SKU_GONE, CartItemAvailability.AVAILABLE);
    }

    @Test
    @DisplayName("P-22-b 判据⑦：刚好买得起（quantity == 真实库存）不算库存不足 —— 边界那侧要有行才测得出比较符写反")
    void exactlyEnoughStockIsNotShort() {
        OmsCartItem exact = item(1L, 30L, 31L, "100.00");
        exact.setQuantity(6); // 夹具：stock 10 − lock 4 = 6

        List<CartPromotionItem> result = calc(List.of(exact),
                List.of(product(30L, 1, 1, 0, sku(31L, "100.00", "80.00"))));

        assertThat(rowOf(result, 1L).getRealStock()).isEqualTo(6);
        assertThat(rowOf(result, 1L).getAvailability())
                .as("把判据写成 realStock <= quantity 会把这行赶进失效区（变异已现证它真的会红）")
                .isEqualTo(CartItemAvailability.AVAILABLE);
    }
}
