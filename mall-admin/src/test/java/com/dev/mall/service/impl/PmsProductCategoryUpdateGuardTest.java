package com.dev.mall.service.impl;

import com.dev.mall.dao.PmsProductCategoryAttributeRelationDao;
import com.dev.mall.dto.PmsProductCategoryParam;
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
 * 批305 · **T-42 同族的第三处**：商品分类 `update` 里那一格「筛选属性关联」。
 *
 * <p>判的是什么：`PmsProductCategoryServiceImpl.update` 改前是
 * {@code if(!isEmpty(attrIds)) {删+插} else {删}} ⇒ **载荷缺键**（{@code null}）与**提交空数组**（{@code []}）
 * 挤在同一支 ⇒ 少提交一个键就把该分类的筛选属性**静默清空**、不报任何错。
 * 与批15（商品 `update` 的七类）、批298（其中最后两类的判据网）**同形状** ⇒ 同一条口径：
 * <b>键在才动、键不在不碰</b>（对照实现 {@code PmsProductServiceImpl#replaceOnlyWhenSubmitted}）。
 *
 * <p>🔴 判据用 {@code verify(never())} 钉**"这一条 SQL 到底有没有被调"**，不靠"结果为零"反证 ——
 * {@code PmsProductCategoryService} 接口上有 {@code @Transactional}，清空与"压根没动"在库里都可能读成"这条没了"。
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

    /** ⚠️ `parentId` 必须给：`setCategoryLevel` 里 `getParentId() == 0` 会对 null 拆箱 NPE。 */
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
        // 阳性对照：不是"整条 update 早退了" —— 分类主行照样更新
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
