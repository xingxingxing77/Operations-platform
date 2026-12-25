package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.service.impl.PmsProductAttributeServiceImpl;

import com.dev.mall.mapper.PmsProductAttributeCategoryMapper;
import com.dev.mall.mapper.PmsProductAttributeMapper;
import com.dev.mall.model.PmsProductAttribute;
import com.dev.mall.model.PmsProductAttributeCategory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商品属性/参数批量删除时，各分类的计数回退必须按每条记录自己的归属分桶。
 *
 * <p>旧实现 {@code delete(ids)} 只读 {@code ids.get(0)} 一条来决定「分类 + 类型」，删完只回退那一处
 * 的一个计数；批量删除跨分类（或混着属性 type=0 与参数 type=1）时，其余分类的计数不会减少，
 * 数量从此对不上；首条 id 不存在时旧代码还会在 {@code selectByPrimaryKey} 上直接抛空指针。
 *
 * <p>不起 Spring 容器：两个 mapper 用 Mockito 替身，直接断言传入分类对象上的计数字段。
 */
class ProductAttributeBatchDeleteCountTest {

    private final PmsProductAttributeMapper productAttributeMapper = mock(PmsProductAttributeMapper.class);
    private final PmsProductAttributeCategoryMapper categoryMapper = mock(PmsProductAttributeCategoryMapper.class);
    private final PmsProductAttributeServiceImpl service = new PmsProductAttributeServiceImpl();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "productAttributeMapper", productAttributeMapper);
        ReflectionTestUtils.setField(service, "productAttributeCategoryMapper", categoryMapper);
    }

    private static PmsProductAttribute attr(long id, Long categoryId, Integer type) {
        PmsProductAttribute row = new PmsProductAttribute();
        row.setId(id);
        row.setProductAttributeCategoryId(categoryId);
        row.setType(type);
        return row;
    }

    private static PmsProductAttributeCategory category(long id, Integer attributeCount, Integer paramCount) {
        PmsProductAttributeCategory row = new PmsProductAttributeCategory();
        row.setId(id);
        row.setAttributeCount(attributeCount);
        row.setParamCount(paramCount);
        return row;
    }

    @Test
    @DisplayName("E段-批345：跨分类 + 混类型批删 ⇒ 每个分类的两个计数各自按自己的行数回退")
    void mixedBatchDecrementsPerCategoryPerType() {
        when(productAttributeMapper.selectByExample(any())).thenReturn(List.of(
                attr(1L, 10L, 0), attr(2L, 10L, 1), attr(3L, 20L, 0)));
        when(productAttributeMapper.deleteByExample(any())).thenReturn(3);
        PmsProductAttributeCategory cat10 = category(10L, 5, 4);
        PmsProductAttributeCategory cat20 = category(20L, 2, 1);
        when(categoryMapper.selectByPrimaryKey(10L)).thenReturn(cat10);
        when(categoryMapper.selectByPrimaryKey(20L)).thenReturn(cat20);

        int deleted = service.delete(List.of(1L, 2L, 3L));

        assertThat(deleted).isEqualTo(3);
        assertThat(cat10.getAttributeCount()).as("分类10：含 1 枚属性 ⇒ 5-1").isEqualTo(4);
        assertThat(cat10.getParamCount()).as("分类10：含 1 枚参数 ⇒ 4-1").isEqualTo(3);
        assertThat(cat20.getAttributeCount()).as("分类20：含 1 枚属性 ⇒ 2-1（改前这里一处都不减）").isEqualTo(1);
        assertThat(cat20.getParamCount()).as("分类20：无参数行 ⇒ 不动").isEqualTo(1);
        verify(categoryMapper, times(2)).updateByPrimaryKey(any());
    }

    @Test
    @DisplayName("E段-批345：旧写法只认 ids.get(0) —— 单分类单类型的形状照旧正确（阳性对照）")
    void singleBucketStaysCorrect() {
        when(productAttributeMapper.selectByExample(any())).thenReturn(List.of(attr(1L, 10L, 0)));
        when(productAttributeMapper.deleteByExample(any())).thenReturn(1);
        PmsProductAttributeCategory cat10 = category(10L, 5, 4);
        when(categoryMapper.selectByPrimaryKey(10L)).thenReturn(cat10);

        assertThat(service.delete(List.of(1L))).isEqualTo(1);
        assertThat(cat10.getAttributeCount()).isEqualTo(4);
        assertThat(cat10.getParamCount()).isEqualTo(4);
    }

    @Test
    @DisplayName("E段-批345：计数不被打穿到负数（库里本来就少计时也停在 0）")
    void countersNeverGoNegative() {
        when(productAttributeMapper.selectByExample(any())).thenReturn(List.of(attr(1L, 10L, 0), attr(2L, 10L, 0)));
        when(productAttributeMapper.deleteByExample(any())).thenReturn(2);
        PmsProductAttributeCategory cat10 = category(10L, 1, 0);
        when(categoryMapper.selectByPrimaryKey(10L)).thenReturn(cat10);

        service.delete(List.of(1L, 2L));

        assertThat(cat10.getAttributeCount()).isZero();
    }

    @Test
    @DisplayName("E段-批345：ids 为空 / 首枚不存在 ⇒ 平静返回 0，不再 NPE（旧码在这一格上直接炸）")
    void emptyAndUnknownIdsAreCalm() {
        assertThat(service.delete(List.of())).isZero();
        verify(productAttributeMapper, never()).deleteByExample(any());

        when(productAttributeMapper.selectByExample(any())).thenReturn(List.of());
        when(productAttributeMapper.deleteByExample(any())).thenReturn(0);
        assertThat(service.delete(List.of(999L))).isZero();
        verify(categoryMapper, never()).updateByPrimaryKey(any());
        verify(categoryMapper, never()).selectByPrimaryKey(anyLong());
    }
}
