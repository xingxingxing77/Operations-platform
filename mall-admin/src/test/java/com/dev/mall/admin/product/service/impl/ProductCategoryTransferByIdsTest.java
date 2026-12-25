package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.service.impl.PmsProductServiceImpl;

import com.dev.mall.mapper.PmsProductCategoryMapper;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsProductCategory;
import com.dev.mall.model.PmsProductExample;
import com.dev.mall.admin.product.service.ProductIndexSyncService;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 按商品 id 列表批量转移分类的验证（纯 mock 单测；与按整类转移的既有用例同族）。
 *
 * <p>覆盖四点：① 空 ids / 目标分类不存在 ⇒ 用原话拒绝且写路径零交互；② UPDATE 条件必须是
 * 「id IN ids AND category ≠ target」<strong>OR</strong>「id IN ids AND category IS NULL」——
 * SQL 三值逻辑下只写 {@code <>} 会漏掉分类为 NULL 的商品（它们恰恰最需要被指派）；
 * ③ 更新记录同时改 product_category_id 与 product_category_name 两列，并触发 ES 索引刷新；
 * ④ 回放（商品已全在目标分类）时 update 影响 0 行，返回 0 不算错（幂等）。
 */
class ProductCategoryTransferByIdsTest {

    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);
    private final PmsProductCategoryMapper productCategoryMapper = mock(PmsProductCategoryMapper.class);
    private final ProductIndexSyncService indexSyncService = mock(ProductIndexSyncService.class);
    private final PmsProductServiceImpl service = new PmsProductServiceImpl();

    ProductCategoryTransferByIdsTest() {
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "productCategoryMapper", productCategoryMapper);
        ReflectionTestUtils.setField(service, "productIndexSyncService", indexSyncService);
    }

    @Test
    @DisplayName("批180 判据①：空 ids / 目标不存在 ⇒ 原话拒绝，写路径零交互（守卫先于写路径）")
    void guardsRejectBeforeAnyWrite() {
        assertThatThrownBy(() -> service.transferProductCategoryByIds(List.of(), 3L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("先勾选");
        assertThatThrownBy(() -> service.transferProductCategoryByIds(null, 3L))
                .isInstanceOf(IllegalArgumentException.class);
        when(productCategoryMapper.selectByPrimaryKey(424242L)).thenReturn(null);
        assertThatThrownBy(() -> service.transferProductCategoryByIds(List.of(7L, 41L), 424242L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("目标分类不存在")
                .hasMessageContaining("没有移动任何商品");

        verifyNoInteractions(productMapper, indexSyncService);
    }

    @Test
    @DisplayName("批180 判据②：UPDATE 条件 = (id IN ids AND category≠target) OR (id IN ids AND category IS NULL)，record 两列同改")
    void updateCarriesBothBranchesBothColumnsAndRefresh() {
        PmsProductCategory target = new PmsProductCategory();
        target.setId(3L);
        target.setName("华为");
        when(productCategoryMapper.selectByPrimaryKey(3L)).thenReturn(target);
        when(productMapper.updateByExampleSelective(any(), any())).thenReturn(2);

        int moved = service.transferProductCategoryByIds(List.of(7L, 41L), 3L);

        assertThat(moved).isEqualTo(2);
        ArgumentCaptor<PmsProduct> recordCaptor = ArgumentCaptor.forClass(PmsProduct.class);
        ArgumentCaptor<PmsProductExample> exampleCaptor = ArgumentCaptor.forClass(PmsProductExample.class);
        verify(productMapper).updateByExampleSelective(recordCaptor.capture(), exampleCaptor.capture());
        assertThat(recordCaptor.getValue().getProductCategoryId()).isEqualTo(3L);
        assertThat(recordCaptor.getValue().getProductCategoryName()).isEqualTo("华为");

        PmsProductExample example = exampleCaptor.getValue();
        assertThat(example.getOredCriteria()).as("必须有两个 OR 分支：≠target 与 IS NULL（三值逻辑下 <> 漏 NULL 行）").hasSize(2);
        assertThat(example.getOredCriteria().get(0).getAllCriteria())
                .anySatisfy(c -> assertThat(c.getCondition()).startsWith("product_category_id"))
                .anySatisfy(c -> assertThat(c.getCondition()).startsWith("id"));
        assertThat(example.getOredCriteria().get(1).getAllCriteria())
                .anySatisfy(c -> assertThat(c.getCondition()).containsIgnoringCase("is null"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Long>> idsCaptor = ArgumentCaptor.forClass((Class) List.class);
        verify(indexSyncService).refreshAfterCommit(idsCaptor.capture());
        assertThat(idsCaptor.getValue()).containsExactly(7L, 41L);
    }

    @Test
    @DisplayName("批180 判据③：回放（全部已在目标分类）⇒ update 0 行 ⇒ 返回 0 不抛（幂等）")
    void replayIsASuccessfulNoOp() {
        PmsProductCategory target = new PmsProductCategory();
        target.setId(3L);
        target.setName("华为");
        when(productCategoryMapper.selectByPrimaryKey(3L)).thenReturn(target);
        when(productMapper.updateByExampleSelective(any(), any())).thenReturn(0);

        assertThat(service.transferProductCategoryByIds(List.of(7L), 3L)).isZero();
    }
}
