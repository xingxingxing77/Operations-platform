package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.service.impl.PmsProductCategoryServiceImpl;

import com.dev.mall.admin.product.dao.PmsProductCategoryAttributeRelationDao;
import com.dev.mall.admin.product.dto.PmsProductCategoryParam;
import com.dev.mall.mapper.PmsProductCategoryAttributeRelationMapper;
import com.dev.mall.mapper.PmsProductCategoryMapper;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProductCategoryAttributeRelation;
import com.dev.mall.model.PmsProductCategoryAttributeRelationExample;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 商品分类更新（{@code PmsProductCategoryServiceImpl.update}）中「筛选属性关联」的守卫测试。
 *
 * <p>改前实现是 {@code if(!isEmpty(attrIds)) {删+插} else {删}}：请求体里缺键（{@code null}）
 * 与显式提交空数组（{@code []}）落在同一分支，前端少提交一个键就会把该分类已有的筛选属性
 * 静默清空且不报错。本测试锁定正确语义：<b>键在才动、键不在不碰</b>
 * （对照既有实现 {@code PmsProductServiceImpl#replaceOnlyWhenSubmitted}）。
 *
 * <p>断言用 {@code verify(never())} 直接验证"对应 SQL 到底有没有被调用"，不靠"结果为零"反证：
 * {@code PmsProductCategoryService} 接口上有 {@code @Transactional}，被清空与压根没动在库里都可能读成"没有记录"。
 */
class PmsProductCategoryUpdateGuardTest {

    private PmsProductCategoryMapper categoryMapper;
    private PmsProductMapper productMapper;
    private PmsProductCategoryAttributeRelationMapper relationMapper;
    private PmsProductCategoryAttributeRelationDao relationDao;
    private PmsProductCategoryServiceImpl service;

    @BeforeEach
    void setUp() {
        categoryMapper = mock(PmsProductCategoryMapper.class);
        productMapper = mock(PmsProductMapper.class);
        relationMapper = mock(PmsProductCategoryAttributeRelationMapper.class);
        relationDao = mock(PmsProductCategoryAttributeRelationDao.class);
        service = new PmsProductCategoryServiceImpl();
        ReflectionTestUtils.setField(service, "productCategoryMapper", categoryMapper);
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "productCategoryAttributeRelationMapper", relationMapper);
        ReflectionTestUtils.setField(service, "productCategoryAttributeRelationDao", relationDao);
    }

    /** {@code parentId} 必须给值：{@code setCategoryLevel} 里 {@code getParentId() == 0} 会对 null 拆箱抛 NPE。 */
    private static PmsProductCategoryParam param(List<Long> attrIds) {
        PmsProductCategoryParam p = new PmsProductCategoryParam();
        p.setParentId(0L);
        p.setName("测试分类");
        p.setProductAttributeIdList(attrIds);
        return p;
    }

    @Test
    void missingAttributeKey_keepsExistingRelations_andStillUpdatesTheRow() {
        service.update(11L, param(null));

        verify(relationMapper, never()).deleteByExample(any(PmsProductCategoryAttributeRelationExample.class));
        verify(relationDao, never()).insertList(anyList());
        // 正向对照：update 并没有整体早退，分类主行照样被更新
        verify(categoryMapper, times(1)).updateByPrimaryKeySelective(any());
    }

    @Test
    void emptyAttributeList_clearsRelations_andInsertsNothing() {
        service.update(11L, param(Collections.emptyList()));

        // 键在且是空数组 ⇒ 用户显式清空，这是预期的：删一次、不插
        verify(relationMapper, times(1)).deleteByExample(any(PmsProductCategoryAttributeRelationExample.class));
        verify(relationDao, never()).insertList(anyList());
    }

    @Test
    void nonEmptyAttributeList_replacesRelations() {
        service.update(11L, param(Arrays.asList(7L, 8L)));

        verify(relationMapper, times(1)).deleteByExample(any(PmsProductCategoryAttributeRelationExample.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PmsProductCategoryAttributeRelation>> cap = ArgumentCaptor.forClass(List.class);
        verify(relationDao, times(1)).insertList(cap.capture());
        assertThat(cap.getValue()).hasSize(2);
        assertThat(cap.getValue()).extracting(PmsProductCategoryAttributeRelation::getProductAttributeId)
                .containsExactlyInAnyOrder(7L, 8L);
        assertThat(cap.getValue()).extracting(PmsProductCategoryAttributeRelation::getProductCategoryId)
                .containsOnly(11L);
    }
}
