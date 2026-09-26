package com.dev.mall.portal.service.impl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.mapper.OmsCartItemMapper;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.PmsSkuStockMapper;
import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.service.UmsMemberService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P-29：加入购物车要核入参指向的商品/规格真的在。
 *
 * <p>改前 {@code add} 拿任意 {@code productId} 直接插行，插完回 200。真正的代价在后面：那条悬空行使
 * {@code /cart/list/promotion} 整页 500（见 {@link CartPromotionUnavailableTest}），也就是一个错入参能把
 * 这个会员的购物车页长期打死。写侧挡一道比读侧替它兜便宜，所以这里钉的是「不许插进去」，不是「响应好不好看」。
 *
 * <p>零容器：只 stub 三条 mapper，不碰库。
 */
class CartItemProductGuardTest {

    private final OmsCartItemMapper cartItemMapper = mock(OmsCartItemMapper.class);
    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);
    private final PmsSkuStockMapper skuStockMapper = mock(PmsSkuStockMapper.class);
    private final UmsMemberService memberService = mock(UmsMemberService.class);
    private final OmsCartItemServiceImpl service = new OmsCartItemServiceImpl();

    /** @param skuOwnerProductId 该规格实际挂在哪个商品下（用来跑「串商品」那一发） */
    private OmsCartItemServiceImpl serviceWith(Long existingProductId, Long existingSkuId, Long skuOwnerProductId) {
        ReflectionTestUtils.setField(service, "cartItemMapper", cartItemMapper);
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "skuStockMapper", skuStockMapper);
        ReflectionTestUtils.setField(service, "memberService", memberService);
        when(memberService.getCurrentMember()).thenReturn(member());
        // 🔴 这两枚桩必须带价：批32 之后写口会用库里的 price/productName/... 覆盖提交的那份（P-25），
        //    而「两张表都没价就拒」这条分支在 {@code CartItemServerPriceTest} 里单独钉 —— 本卡测的是存在性，
        //    不该顺带把"没价"这种事混进来当噪声。
        when(productMapper.selectByPrimaryKey(anyLong()))
                .thenAnswer(inv -> {
                    if (!existingProductId.equals(inv.getArgument(0))) {
                        return null;
                    }
                    PmsProduct product = new PmsProduct();
                    product.setPrice(new BigDecimal("2699.00"));
                    product.setProductCategoryId(19L);
                    return product;
                });
        when(skuStockMapper.selectByPrimaryKey(anyLong())).thenAnswer(inv -> {
            if (!existingSkuId.equals(inv.getArgument(0))) {
                return null;
            }
            PmsSkuStock skuStock = new PmsSkuStock();
            skuStock.setId(existingSkuId);
            skuStock.setProductId(skuOwnerProductId);
            skuStock.setPrice(new BigDecimal("2999.00"));
            return skuStock;
        });
        when(cartItemMapper.insert(any(OmsCartItem.class))).thenReturn(1);
        return service;
    }

    private UmsMember member() {
        UmsMember member = new UmsMember();
        member.setId(7L);
        member.setNickname("探针会员");
        return member;
    }

    private OmsCartItem request(Long productId, Long productSkuId) {
        OmsCartItem cartItem = new OmsCartItem();
        cartItem.setProductId(productId);
        cartItem.setProductSkuId(productSkuId);
        cartItem.setQuantity(1);
        cartItem.setPrice(new BigDecimal("1999.00"));
        return cartItem;
    }

    @Test
    @DisplayName("P-29 判据：商品不存在 ⇒  ApiException 且一行都不许落库")
    void unknownProductIsRejectedAndNothingIsInserted() {
        OmsCartItemServiceImpl service = serviceWith(30L, 31L, 30L);

        assertThatThrownBy(() -> service.add(request(999999L, null)))
                .isInstanceOf(ApiException.class)
                .hasMessage("商品不存在");
        verify(cartItemMapper, never()).insert(any(OmsCartItem.class));
    }

    @Test
    @DisplayName("P-29 阳性对照：真商品 + 属于它的规格 ⇒ 照常加购成功（否则上一条是恒真的假绿）")
    void realProductAndItsOwnSkuStillGetAdded() {
        OmsCartItemServiceImpl service = serviceWith(30L, 31L, 30L);

        assertThat(service.add(request(30L, 31L))).isEqualTo(1);
        verify(cartItemMapper).insert(any(OmsCartItem.class));
    }

    @Test
    @DisplayName("P-29 判据：规格存在但不属于这个商品 ⇒ 按「规格不存在」拒，不许串商品")
    void skuOfAnotherProductIsRejected() {
        OmsCartItemServiceImpl service = serviceWith(30L, 31L, 40L);

        assertThatThrownBy(() -> service.add(request(30L, 31L)))
                .isInstanceOf(ApiException.class)
                .hasMessage("商品规格不存在");
        verify(cartItemMapper, never()).insert(any(OmsCartItem.class));
    }

    @Test
    @DisplayName("P-29 边界：不带规格的 SPU 级加购只核商品，不核上架/删除标记（那是下单链路的口径）")
    void skulessAddOnlyNeedsTheProductRow() {
        OmsCartItemServiceImpl service = serviceWith(30L, 31L, 30L);
        PmsProduct existing = new PmsProduct();
        existing.setDeleteStatus(1);
        existing.setPublishStatus(0);
        existing.setPrice(new BigDecimal("2699.00"));   // 这条覆盖掉了带价的桩，所以价要自己补上（P-25 之后没价就拒）
        when(productMapper.selectByPrimaryKey(30L)).thenReturn(existing);

        assertThat(service.add(request(30L, null))).isEqualTo(1);
    }

    @Test
    @DisplayName("P-29 判据：productId 干脆没给 ⇒ 选择商品，而不是拿 null 去插行")
    void missingProductIdIsRejected() {
        OmsCartItemServiceImpl service = serviceWith(30L, 31L, 30L);

        assertThatThrownBy(() -> service.add(request(null, null)))
                .isInstanceOf(ApiException.class)
                .hasMessage("请选择商品");
        verify(cartItemMapper, never()).insert(any(OmsCartItem.class));
    }
}
