package com.dev.mall.portal.marketing.service.impl;

import com.dev.mall.portal.marketing.service.impl.UmsMemberCouponServiceImpl;

import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.SmsCouponMapper;
import com.dev.mall.mapper.SmsCouponProductCategoryRelationMapper;
import com.dev.mall.mapper.SmsCouponProductRelationMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.SmsCoupon;
import com.dev.mall.model.SmsCouponProductRelation;
import com.dev.mall.portal.marketing.dao.SmsCouponDiscountDao;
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
 * {@code listByProduct} 对不存在或已删除的商品必须返回空列表，而不是抛空指针异常。
 *
 * <p>修复前，{@code UmsMemberCouponServiceImpl} 拿到 {@code productMapper.selectByPrimaryKey(productId)}
 * 的结果后直接调用 {@code product.getProductCategoryId()}，商品为 null 时裸抛 NPE，
 * {@code GET /member/coupon/listByProduct/{不存在id}} 返回 HTTP 500。
 * <p>本测试不启动 Spring 容器：四个 mapper 与折扣 DAO 全部用 mock。
 */
class CouponListByProductGuardTest {

    private final SmsCouponProductRelationMapper relationMapper = mock(SmsCouponProductRelationMapper.class);
    private final SmsCouponProductCategoryRelationMapper categoryMapper = mock(SmsCouponProductCategoryRelationMapper.class);
    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);
    private final SmsCouponMapper couponMapper = mock(SmsCouponMapper.class);
    /** {@code listByProduct} 末尾带有守卫式的折扣列回显逻辑，必须注入这个 DAO，否则本类的正常路径用例会因此 NPE。 */
    private final SmsCouponDiscountDao discountDao = mock(SmsCouponDiscountDao.class);
    private final UmsMemberCouponServiceImpl service = new UmsMemberCouponServiceImpl();

    private void wire() {
        ReflectionTestUtils.setField(service, "couponProductRelationMapper", relationMapper);
        ReflectionTestUtils.setField(service, "couponProductCategoryRelationMapper", categoryMapper);
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "couponMapper", couponMapper);
        ReflectionTestUtils.setField(service, "smsCouponDiscountDao", discountDao);
        // 把 countDiscountColumn() 打桩为 0，模拟「库里还没有折扣列」的形态：服务探测到列不存在就不再引用该列，
        // 行为与迁移前一致，因此生产码也不需要为这一列补 null 兜底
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
