package com.dev.mall.portal.order.dto;

import com.dev.mall.portal.order.service.impl.OmsPortalOrderServiceImpl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.portal.order.dto.CartItemAvailability;
import com.dev.mall.portal.order.dto.CartPromotionItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证下单/试算共用的购物车可售守卫：车里有不可买的行就整单拒绝，并在错误信息里点名是哪一行。
 *
 * <p>守卫不自己判断"能不能买"：该判定统一收在 {@code OmsPromotionServiceImpl.availabilityOf} 一处，
 * 守卫只消费它算好的 {@code availability}。在守卫里重算就是两套判定逻辑，迟早会不一致。
 *
 * <p>为什么"整单拒"而不是"跳过那一行"：下单是<b>写</b>操作，静默少一行意味着少发一件货却照收
 * 其他行的钱，比整单报错更难排查。
 */
class OrderSellableGuardTest {

    private final OmsPortalOrderServiceImpl service = new OmsPortalOrderServiceImpl();

    private CartPromotionItem item(long id, String name, CartItemAvailability availability) {
        CartPromotionItem item = new CartPromotionItem();
        item.setId(id);
        item.setProductId(26L);
        item.setProductSkuId(99L);
        item.setProductName(name);
        item.setQuantity(1);
        item.setPrice(new BigDecimal("199.00"));
        item.setAvailability(availability);
        return item;
    }

    private void guard(List<CartPromotionItem> items) {
        ReflectionTestUtils.invokeMethod(service, "assertAllSellable", items);
    }

    @Test
    @DisplayName("P-31 判据①：全是 AVAILABLE ⇒ 放行")
    void sellableCartPasses() {
        assertThatCode(() -> guard(List.of(item(1L, "甲", CartItemAvailability.AVAILABLE),
                item(2L, "乙", CartItemAvailability.AVAILABLE)))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("P-31 判据②：这一列整个是 null（旧构建/裸列表）⇒ 放行 —— 没证据不下结论")
    void unknownAvailabilityDoesNotBlock() {
        assertThatCode(() -> guard(List.of(item(1L, "甲", null)))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("P-31 判据③：下架行被拒，且文案点名是哪件商品、为什么")
    void offShelfRowIsRejectedByName() {
        assertThatThrownBy(() -> guard(List.of(item(1L, "华为 P20", CartItemAvailability.PRODUCT_OFF_SHELF))))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("华为 P20")
                .hasMessageContaining("商品已下架");
    }

    @Test
    @DisplayName("P-31 判据④：库存不足也拦（批35 只标记，本批让它真挡得住）")
    void stockShortRowIsRejected() {
        assertThatThrownBy(() -> guard(List.of(item(1L, "小米8", CartItemAvailability.STOCK_SHORT))))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("小米8")
                .hasMessageContaining("库存不足");
    }

    @Test
    @DisplayName("P-31 判据⑤：混合车 ⇒ 一次报全部坏行并带件数，好行不被静默丢掉")
    void mixedCartReportsEveryBlockedRowAtOnce() {
        assertThatThrownBy(() -> guard(List.of(
                item(1L, "好行甲", CartItemAvailability.AVAILABLE),
                item(2L, "坏行乙", CartItemAvailability.SKU_GONE),
                item(3L, "坏行丙", CartItemAvailability.PRODUCT_GONE))))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("有 2 件")
                .hasMessageContaining("坏行乙")
                .hasMessageContaining("坏行丙")
                .hasMessageContaining("商品规格已变更")
                .satisfies(e -> org.assertj.core.api.Assertions
                        .assertThat(e.getMessage()).doesNotContain("好行甲"));
    }
}
