package com.dev.mall.admin.marketing.dto;

import com.dev.mall.admin.product.service.impl.PmsBrandServiceImpl;
import com.dev.mall.admin.product.service.impl.PmsProductCategoryServiceImpl;
import com.dev.mall.admin.marketing.service.impl.SmsCouponServiceImpl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.marketing.service.SmsCouponDiscountWriter;
import com.dev.mall.admin.marketing.dao.SmsCouponProductRelationDao;
import com.dev.mall.mapper.PmsBrandMapper;
import com.dev.mall.mapper.PmsProductCategoryAttributeRelationMapper;
import com.dev.mall.mapper.PmsProductCategoryMapper;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.SmsCouponMapper;
import com.dev.mall.mapper.SmsCouponProductRelationMapper;
import com.dev.mall.admin.marketing.dto.SmsCouponParam;
import com.dev.mall.model.PmsBrandExample;
import com.dev.mall.model.PmsProductCategory;
import com.dev.mall.model.PmsProductCategoryAttributeRelationExample;
import com.dev.mall.model.PmsProductCategoryExample;
import com.dev.mall.model.SmsCoupon;
import com.dev.mall.model.SmsCouponProductRelation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 分类删除、品牌删除与券更新三组单元测试，保护两类服务端写保护行为：删除前做引用检查、更新只写提交过的列。
 *
 * <p>三组问题同根：<b>服务端把「该不该动」交给调用方自觉</b>。
 * 分类与品牌的删除曾是一句裸 {@code deleteByPrimaryKey/deleteByExample} ——
 * 名下有在册商品也照删（商品留下悬空 {@code product_category_id} / {@code brand_id} 与陈旧 {@code brand_name}，
 * 子分类挂在不存在的父级下），而既有的「先转移商品再删」类动作（分类转移、{@code /brand/counts} 的数量展示）
 * 一个没有强制、一个只供前端展示 ⇒ <b>前端拦不等于服务端受保护</b>，删除口必须自己检查。
 *
 * <p>券更新曾用 {@code updateByPrimaryKey}（全行写）：只改名字的提交把 {@code count/platform/type/publish_count/
 * use_type/start_time/end_time} 全清成 NULL 还回 code:200；商品关系两支更糟 —— 判定只看<b>本次提交</b>的
 * {@code useType}（漏传即 NPE），且「没带列表」被当成「清空关系」。
 * 现在的契约：<b>键在才动、键不在不碰；空列表 = 显式清空</b>。
 */
class DeleteCascadeAndFullRowWriteTest {

    private static final long CAT = 41L;
    private static final long BRAND = 7L;
    private static final long COUPON = 12L;

    private PmsProductCategoryMapper categoryMapper;
    private PmsProductMapper productMapper;
    private PmsProductCategoryAttributeRelationMapper relationMapper;
    private PmsProductCategoryServiceImpl categoryService;

    private PmsBrandMapper brandMapper;
    private PmsBrandServiceImpl brandService;

    private SmsCouponMapper couponMapper;
    private SmsCouponProductRelationMapper couponProductRelationMapper;
    private SmsCouponProductRelationDao couponProductRelationDao;
    private SmsCouponDiscountWriter discountWriter;
    private SmsCouponServiceImpl couponService;

    @BeforeEach
    void setUp() {
        categoryMapper = mock(PmsProductCategoryMapper.class);
        productMapper = mock(PmsProductMapper.class);
        relationMapper = mock(PmsProductCategoryAttributeRelationMapper.class);
        categoryService = new PmsProductCategoryServiceImpl();
        ReflectionTestUtils.setField(categoryService, "productCategoryMapper", categoryMapper);
        ReflectionTestUtils.setField(categoryService, "productMapper", productMapper);
        ReflectionTestUtils.setField(categoryService, "productCategoryAttributeRelationMapper", relationMapper);

        brandMapper = mock(PmsBrandMapper.class);
        brandService = new PmsBrandServiceImpl();
        ReflectionTestUtils.setField(brandService, "brandMapper", brandMapper);
        ReflectionTestUtils.setField(brandService, "productMapper", productMapper);

        couponMapper = mock(SmsCouponMapper.class);
        couponProductRelationMapper = mock(SmsCouponProductRelationMapper.class);
        couponProductRelationDao = mock(SmsCouponProductRelationDao.class);
        discountWriter = mock(SmsCouponDiscountWriter.class);
        couponService = new SmsCouponServiceImpl();
        ReflectionTestUtils.setField(couponService, "couponMapper", couponMapper);
        ReflectionTestUtils.setField(couponService, "productRelationMapper", couponProductRelationMapper);
        ReflectionTestUtils.setField(couponService, "productRelationDao", couponProductRelationDao);
        ReflectionTestUtils.setField(couponService, "discountWriter", discountWriter);
    }

    private static PmsProductCategory category() {
        PmsProductCategory c = new PmsProductCategory();
        c.setId(CAT);
        c.setName("it-cat");
        c.setParentId(0L);
        return c;
    }

    // ── 分类 ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("判据①a：名下有在册商品 ⇒ 拒删，且**一行都没删**（改前会留下悬空 product_category_id）")
    void categoryWithProductsCannotBeDeleted() {
        when(categoryMapper.selectByPrimaryKey(CAT)).thenReturn(category());
        when(productMapper.countByExample(any())).thenReturn(3L);

        ApiException e = assertThrows(ApiException.class, () -> categoryService.delete(CAT));
        assertTrue(e.getMessage().contains("3 个在册商品"), "要把数量说清，实得：" + e.getMessage());
        verify(categoryMapper, never()).deleteByPrimaryKey(any());
        verify(relationMapper, never()).deleteByExample(any());
    }

    @Test
    @DisplayName("判据①b：有子分类 ⇒ 拒删（子分类会挂在不存在的父级下）")
    void categoryWithChildrenCannotBeDeleted() {
        when(categoryMapper.selectByPrimaryKey(CAT)).thenReturn(category());
        // 商品数 0、子分类数 2 —— 两个 count 分别来自 productMapper 与 categoryMapper
        when(productMapper.countByExample(any())).thenReturn(0L);
        when(categoryMapper.countByExample(any(PmsProductCategoryExample.class))).thenReturn(2L);

        ApiException e = assertThrows(ApiException.class, () -> categoryService.delete(CAT));
        assertTrue(e.getMessage().contains("子分类"), "实得：" + e.getMessage());
        verify(categoryMapper, never()).deleteByPrimaryKey(any());
    }

    @Test
    @DisplayName("判据①c（阳性对照）：干净分类删得掉，且分类↔属性关系同批清掉")
    void cleanCategoryDeletesWithItsRelations() {
        when(categoryMapper.selectByPrimaryKey(CAT)).thenReturn(category());
        when(productMapper.countByExample(any())).thenReturn(0L);
        when(categoryMapper.countByExample(any(PmsProductCategoryExample.class))).thenReturn(0L);
        when(categoryMapper.deleteByPrimaryKey(CAT)).thenReturn(1);
        when(relationMapper.deleteByExample(any(PmsProductCategoryAttributeRelationExample.class))).thenReturn(2);

        assertEquals(1, categoryService.delete(CAT));
        verify(relationMapper).deleteByExample(any(PmsProductCategoryAttributeRelationExample.class));
    }

    @Test
    @DisplayName("判据①d：分类不存在 ⇒ 拒（⛔ 不是「删了个 0 行也算成功」）")
    void missingCategoryIsRejected() {
        when(categoryMapper.selectByPrimaryKey(999L)).thenReturn(null);
        assertThrows(ApiException.class, () -> categoryService.delete(999L));
        verifyNoInteractions(productMapper);
        verify(categoryMapper, never()).deleteByPrimaryKey(any());
    }

    // ── 品牌 ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("判据②a：单删品牌时名下有在册商品 ⇒ 拒（改前留下悬空 brand_id + 陈旧 brand_name）")
    void brandWithProductsCannotBeDeleted() {
        when(productMapper.countByExample(any())).thenReturn(5L);
        ApiException e = assertThrows(ApiException.class, () -> brandService.deleteBrand(BRAND));
        assertTrue(e.getMessage().contains("5 个在册商品"), "实得：" + e.getMessage());
        verify(brandMapper, never()).deleteByPrimaryKey(any());
    }

    @Test
    @DisplayName("判据②b：批删里混一枚有商品的品牌 ⇒ 整批拒、一行都不删（⛔ 不许「删掉一半」）")
    void batchBrandDeleteRejectsTheWholeSet() {
        when(productMapper.countByExample(any())).thenReturn(0L, 1L);
        assertThrows(ApiException.class, () -> brandService.deleteBrand(List.of(1L, 2L)));
        verify(brandMapper, never()).deleteByExample(any(PmsBrandExample.class));
    }

    @Test
    @DisplayName("判据②c：空 ids ⇒ 拒且不碰 mapper（MBG 的 andIdIn(空列表) 会抛成裸 500）")
    void emptyBrandIdsRejected() {
        assertThrows(ApiException.class, () -> brandService.deleteBrand(new ArrayList<>()));
        verifyNoInteractions(brandMapper);
    }

    @Test
    @DisplayName("判据②d（阳性对照）：名下没商品的品牌照常删得掉")
    void freeBrandStillDeletes() {
        when(productMapper.countByExample(any())).thenReturn(0L);
        when(brandMapper.deleteByExample(any(PmsBrandExample.class))).thenReturn(1);
        assertEquals(1, brandService.deleteBrand(List.of(BRAND)));
    }

    // ── 券更新 ────────────────────────────────────────────────────────

    private SmsCoupon storedCoupon() {
        SmsCoupon stored = new SmsCoupon();
        stored.setId(COUPON);
        stored.setName("原名");
        stored.setCount(100);
        stored.setUseType(2);
        stored.setType(0);
        stored.setPlatform(0);
        stored.setPublishCount(10);
        return stored;
    }

    @Test
    @DisplayName("判据③a：改前是 updateByPrimaryKey（全行写）⇒ 现在必须走 selective；且只改名的请求不带 count/use_type")
    void couponUpdateIsSelectiveNow() {
        when(couponMapper.selectByPrimaryKey(COUPON)).thenReturn(storedCoupon());
        when(couponMapper.updateByPrimaryKeySelective(any())).thenReturn(1);

        SmsCouponParam onlyName = new SmsCouponParam();
        onlyName.setName("新名");
        assertEquals(1, couponService.update(COUPON, onlyName));

        ArgumentCaptor<SmsCoupon> written = ArgumentCaptor.forClass(SmsCoupon.class);
        verify(couponMapper).updateByPrimaryKeySelective(written.capture());
        verify(couponMapper, never()).updateByPrimaryKey(any());
        assertEquals("新名", written.getValue().getName());
        assertNull(written.getValue().getCount(), "没提交的列必须以 null 交给 selective（selective 会跳过它 ⇒ 库里仍是 100）");
        assertNull(written.getValue().getUseType());
    }

    @Test
    @DisplayName("判据③b：use_type=2 但本次**没带**商品关系列表 ⇒ 关系表一次都不碰（改前：把 null 当空列表 ⇒ 整批关系被清空）")
    void untouchedRelationsAreNotWiped() {
        when(couponMapper.selectByPrimaryKey(COUPON)).thenReturn(storedCoupon());
        when(couponMapper.updateByPrimaryKeySelective(any())).thenReturn(1);

        SmsCouponParam onlyName = new SmsCouponParam();
        onlyName.setName("新名");
        onlyName.setUseType(2);   // 明确是「指定商品」券，但没带 productRelationList
        couponService.update(COUPON, onlyName);

        verify(couponProductRelationMapper, never()).deleteByExample(any());
        verify(couponProductRelationDao, never()).insertList(any());
    }

    @Test
    @DisplayName("判据③c：显式提交空列表 = 清空（删关系、不插）；带一行 = 先删后插且 couponId 由服务端盖")
    void explicitEmptyListClearsAndNonEmptyReplaces() {
        when(couponMapper.selectByPrimaryKey(COUPON)).thenReturn(storedCoupon());
        when(couponMapper.updateByPrimaryKeySelective(any())).thenReturn(1);

        SmsCouponParam clear = new SmsCouponParam();
        clear.setUseType(2);
        clear.setProductRelationList(new ArrayList<>());
        couponService.update(COUPON, clear);
        verify(couponProductRelationMapper).deleteByExample(any());
        verify(couponProductRelationDao, never()).insertList(any());

        SmsCouponProductRelation r = new SmsCouponProductRelation();
        r.setCouponId(null);   // 调用方漏盖 ⇒ 服务端必须自己盖
        SmsCouponParam replace = new SmsCouponParam();
        replace.setUseType(2);
        replace.setProductRelationList(new ArrayList<>(List.of(r)));
        couponService.update(COUPON, replace);
        assertEquals(COUPON, r.getCouponId(), "couponId 由服务端决定，⛔ 不接受调用方提交值");
        verify(couponProductRelationDao).insertList(any());
    }

    @Test
    @DisplayName("判据③d：券不存在 ⇒ 拒，且 selective 与关系表都不碰")
    void missingCouponTouchesNothing() {
        when(couponMapper.selectByPrimaryKey(999L)).thenReturn(null);
        SmsCouponParam p = new SmsCouponParam();
        p.setName("x");
        assertThrows(ApiException.class, () -> couponService.update(999L, p));
        verify(couponMapper, never()).updateByPrimaryKeySelective(any());
        verifyNoInteractions(couponProductRelationMapper);
    }

    @Test
    @DisplayName("判据③e：金额/折扣两道守卫仍排在任何写之前（批156/158 那格不许被本批改回来）")
    void discountGuardsStillRunBeforeWrite() {
        when(couponMapper.selectByPrimaryKey(COUPON)).thenReturn(storedCoupon());
        org.mockito.Mockito.doThrow(new IllegalStateException("discount 列不在"))
                .when(discountWriter).assertColumnReady(any());

        SmsCouponParam p = new SmsCouponParam();
        p.setName("x");
        p.setDiscount(new BigDecimal("0.80"));
        assertThrows(IllegalStateException.class, () -> couponService.update(COUPON, p));
        verify(couponMapper, never()).updateByPrimaryKeySelective(any());
    }
}
