package com.dev.mall.portal.service.impl;

import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.SmsCouponMapper;
import com.dev.mall.mapper.SmsCouponProductCategoryRelationMapper;
import com.dev.mall.mapper.SmsCouponProductRelationMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.SmsCoupon;
import com.dev.mall.model.SmsCouponProductRelation;
import com.dev.mall.portal.dao.SmsCouponDiscountDao;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批115（审查修复）：{@code listByProduct} 对不存在/已删商品不许 NPE。
 *
 * <p>改前 {@code UmsMemberCouponServiceImpl:196-198} 拿 {@code productMapper.selectByPrimaryKey(productId)}
 * 后直接 {@code product.getProductCategoryId()} ⇒ 商品为 null 时裸 NPE，
 * {@code GET /member/coupon/listByProduct/{不存在id}} 回 HTTP 500。
 * 零容器：四条 mapper 全 mock。
 */
class CouponListByProductGuardTest {

    private final SmsCouponProductRelationMapper relationMapper = mock(SmsCouponProductRelationMapper.class);
    private final SmsCouponProductCategoryRelationMapper categoryMapper = mock(SmsCouponProductCategoryRelationMapper.class);
    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);
    private final SmsCouponMapper couponMapper = mock(SmsCouponMapper.class);
    /** 批161：{@code listByProduct} 末尾多了守卫式回显 ⇒ 必须注上，否则本类那条阳性对照直接 NPE（批154 踩过同形自伤）。 */
    private final SmsCouponDiscountDao discountDao = mock(SmsCouponDiscountDao.class);
    private final UmsMemberCouponServiceImpl service = new UmsMemberCouponServiceImpl();

    private void wire() {
        ReflectionTestUtils.setField(service, "couponProductRelationMapper", relationMapper);
        ReflectionTestUtils.setField(service, "couponProductCategoryRelationMapper", categoryMapper);
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "couponMapper", couponMapper);
        ReflectionTestUtils.setField(service, "smsCouponDiscountDao", discountDao);
        // 🔴 stub 成 0 = 「未迁移形态」⇒ 探列即返回、一次都不引用该列 ⇒ 本批之前的行为逐字不变（⛔ 不给生产码加 null 兜底）
        when(discountDao.countDiscountColumn()).thenReturn(0);
        when(relationMapper.selectByExample(any())).thenReturn(List.of());
        when(categoryMapper.selectByExample(any())).thenReturn(List.of());
    }

    @Test
    @DisplayName("批115 判据：商品不存在 ⇒ 返回空表不 NPE，且不去查分类关系（改前这里裸抛 NPE）")
    void unknownProductReturnsEmptyInsteadOfNpe() {
        wire();
        when(productMapper.selectByPrimaryKey(999991L)).thenReturn(null);

        assertThat(service.listByProduct(999991L)).isEmpty();
        verify(categoryMapper, never()).selectByExample(any());
        verify(couponMapper, never()).selectByExample(any());
    }

    @Test
    @DisplayName("批115 阳性对照：商品存在且商品关联券命中 ⇒ 照旧查出那张券（守卫不许把正常路径挡死）")
    void existingProductStillResolvesProductCoupons() {
        wire();
        PmsProduct product = new PmsProduct();
        product.setId(36L);
        product.setProductCategoryId(19L);
        when(productMapper.selectByPrimaryKey(36L)).thenReturn(product);
        SmsCouponProductRelation rel = new SmsCouponProductRelation();
        rel.setCouponId(987701L);
        when(relationMapper.selectByExample(any())).thenReturn(List.of(rel));
        SmsCoupon coupon = new SmsCoupon();
        coupon.setId(987701L);
        when(couponMapper.selectByExample(any())).thenReturn(List.of(coupon));

        assertThat(service.listByProduct(36L)).extracting(SmsCoupon::getId).containsExactly(987701L);
        verify(categoryMapper).selectByExample(any());
    }
}