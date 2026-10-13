package com.dev.mall.portal.service.impl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.mapper.OmsCartItemMapper;
import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.OmsCartItemExample;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentCaptor;

/**
 * 批341 · A19（台账 `plan/09` §6 A 段 19 行）：{@code /cart/update/quantity} 的数量守卫。
 *
 * <p>改前 {@code OmsCartItemServiceImpl.updateQuantity} 对 quantity 不判空、不判正负 ⇒ 直接
 * {@code updateByExampleSelective} 写库，购物车行可被写成 {@code -5}/{@code NULL}。下单侧
 * （{@code OmsPortalOrderServiceImpl} 的数量守卫）会拒 ⇒ 属**脏数据档**、不是直接资损；
 * 但读侧券分摊 {@code new BigDecimal(quantity)} 与购物车展示跟着烂。现在与 {@code add():53-56}
 * 同形守卫（同文案），把写口收成同一条线。
 *
 * <p>现库读数（2026-10-13 19:1x，本机 {@code cm-mysql}/mall）：活体（{@code delete_status=0}）脏行 0 条；
 * 仅 1 条软删历史残留（id=115、quantity/price 皆 NULL、{@code delete_status=1}、09-19 创建）。
 *
 * <p>零容器：只 stub 一枚 mapper；HTTP 面的行为证明在 {@code PortalSearchFaceIT}。
 */
class CartUpdateQuantityGuardTest {

    private final OmsCartItemMapper cartItemMapper = mock(OmsCartItemMapper.class);
    private final OmsCartItemServiceImpl service = new OmsCartItemServiceImpl();

    CartUpdateQuantityGuardTest() {
        ReflectionTestUtils.setField(service, "cartItemMapper", cartItemMapper);
    }

    private static Map<String, Object> conditionsOf(OmsCartItemExample example) {
        Map<String, Object> map = new HashMap<>();
        for (OmsCartItemExample.Criterion criterion : example.getOredCriteria().get(0).getAllCriteria()) {
            map.put(criterion.getCondition(), criterion.getValue());
        }
        return map;
    }

    @Test
    @DisplayName("A19：quantity=null 拒，且一行都不许写")
    void nullQuantityIsRejected() {
        assertThatThrownBy(() -> service.updateQuantity(115L, 1L, null))
                .isInstanceOf(ApiException.class)
                .hasMessage("购买数量必须大于 0");
        verify(cartItemMapper, never()).updateByExampleSelective(any(OmsCartItem.class), any(OmsCartItemExample.class));
    }

    @Test
    @DisplayName("A19：quantity=0 拒（0 件行和 -5 一样是脏数据）")
    void zeroQuantityIsRejected() {
        assertThatThrownBy(() -> service.updateQuantity(115L, 1L, 0))
                .isInstanceOf(ApiException.class)
                .hasMessage("购买数量必须大于 0");
        verify(cartItemMapper, never()).updateByExampleSelective(any(OmsCartItem.class), any(OmsCartItemExample.class));
    }

    @Test
    @DisplayName("A19：quantity=-5 拒（改前这一发会把购物车行写成 -5）")
    void negativeQuantityIsRejected() {
        assertThatThrownBy(() -> service.updateQuantity(115L, 1L, -5))
                .isInstanceOf(ApiException.class)
                .hasMessage("购买数量必须大于 0");
        verify(cartItemMapper, never()).updateByExampleSelective(any(OmsCartItem.class), any(OmsCartItemExample.class));
    }

    @Test
    @DisplayName("A19 阳性对照：quantity=3 照常写库，只写 quantity 一列，归属与软删条件仍在")
    void positiveQuantityStillUpdates() {
        when(cartItemMapper.updateByExampleSelective(any(OmsCartItem.class), any(OmsCartItemExample.class))).thenReturn(1);

        assertThat(service.updateQuantity(115L, 1L, 3)).isEqualTo(1);

        ArgumentCaptor<OmsCartItem> row = ArgumentCaptor.forClass(OmsCartItem.class);
        ArgumentCaptor<OmsCartItemExample> example = ArgumentCaptor.forClass(OmsCartItemExample.class);
        verify(cartItemMapper).updateByExampleSelective(row.capture(), example.capture());
        assertThat(row.getValue().getQuantity()).isEqualTo(3);
        assertThat(conditionsOf(example.getValue()))
                .as("会员归属与软删条件不许在加守卫时被误伤")
                .containsEntry("id =", 115L)
                .containsEntry("member_id =", 1L)
                .containsEntry("delete_status =", 0);
    }
}
