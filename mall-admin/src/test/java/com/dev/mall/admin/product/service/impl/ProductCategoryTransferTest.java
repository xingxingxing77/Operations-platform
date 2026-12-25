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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 商品分类转移写口的单元测试（零容器：mapper 与 ES 同步全 mock）。
 *
 * <p>验证四件事：① 守卫先于写路径 —— 目标分类不存在时一次都不许碰 productMapper
 * （update 族有过「先删后插静默清掉兄弟行」的教训：守卫失守的写口会清空或写悬空原值）；
 * ② 源=目标同样零交互；③ 定点 UPDATE 必须同时改 {@code product_category_id} 与冗余列
 * {@code product_category_name}（后者不同步列表会滞留旧分类名），且移动的行要刷新 ES 文档；
 * ④ 源分类下 0 个商品（数据回放后的终态）时返回 0 且不算错（幂等，重试不许变成报错）。
 */
class ProductCategoryTransferTest {

    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);
    private final PmsProductCategoryMapper productCategoryMapper = mock(PmsProductCategoryMapper.class);
    private final ProductIndexSyncService indexSyncService = mock(ProductIndexSyncService.class);
    private final PmsProductServiceImpl service = new PmsProductServiceImpl();

    ProductCategoryTransferTest() {
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "productCategoryMapper", productCategoryMapper);
        ReflectionTestUtils.setField(service, "productIndexSyncService", indexSyncService);
    }

    @Test
    @DisplayName("批175 判据①：目标分类不存在 ⇒ 原话拒绝，且⛔ 一次都不碰商品表（守卫先于写路径）")
    void unknownTargetCategoryRejectedBeforeAnyWrite() {
        when(productCategoryMapper.selectByPrimaryKey(424242L)).thenReturn(null);

        assertThatThrownBy(() -> service.transferProductCategory(6L, 424242L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("目标分类不存在")
                .hasMessageContaining("424242")
                .hasMessageContaining("没有移动任何商品");

        verifyNoInteractions(productMapper);
        verifyNoInteractions(indexSyncService);
    }

    @Test
    @DisplayName("批175 判据②：源=目标 ⇒ 原话拒绝且零交互（这种请求是调用方 bug，不许静默成功）")
    void sameSourceAndTargetRejected() {
        assertThatThrownBy(() -> service.transferProductCategory(6L, 6L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能与源分类相同");

        assertThatThrownBy(() -> service.transferProductCategory(null, 6L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("必须填写");

        verifyNoInteractions(productMapper);
        verifyNoInteractions(productCategoryMapper);
    }

    @Test
    @DisplayName("批175 判据③：定点 UPDATE 两列同改（id + 冗余名），移动的行刷 ES，返回行数透传")
    void transferUpdatesBothColumnsAndRefreshesIndex() {
        PmsProductCategory target = new PmsProductCategory();
        target.setId(3L);
        target.setName("华为");
        when(productCategoryMapper.selectByPrimaryKey(3L)).thenReturn(target);

        PmsProduct first = new PmsProduct();
        first.setId(7L);
        PmsProduct second = new PmsProduct();
        second.setId(41L);
        when(productMapper.selectByExample(any())).thenReturn(List.of(first, second));
        when(productMapper.updateByExampleSelective(any(), any())).thenReturn(2);

        int moved = service.transferProductCategory(6L, 3L);

        assertThat(moved).isEqualTo(2);

        ArgumentCaptor<PmsProductExample> queryCaptor = ArgumentCaptor.forClass(PmsProductExample.class);
        verify(productMapper).selectByExample(queryCaptor.capture());
        assertThat(queryCaptor.getValue().getOredCriteria().get(0).getAllCriteria())
                .as("查询必须按源分类过滤")
                .anySatisfy(criterion -> assertThat(criterion.getCondition()).startsWith("product_category_id"));

        ArgumentCaptor<PmsProduct> recordCaptor = ArgumentCaptor.forClass(PmsProduct.class);
        ArgumentCaptor<PmsProductExample> updateCaptor = ArgumentCaptor.forClass(PmsProductExample.class);
        verify(productMapper).updateByExampleSelective(recordCaptor.capture(), updateCaptor.capture());
        assertThat(recordCaptor.getValue().getProductCategoryId())
                .as("目标分类 id 必须写进 record")
                .isEqualTo(3L);
        assertThat(recordCaptor.getValue().getProductCategoryName())
                .as("冗余列 product_category_name 必须同改成目标名（否则列表滞留旧分类名）")
                .isEqualTo("华为");
        assertThat(updateCaptor.getValue().getOredCriteria().get(0).getAllCriteria())
                .anySatisfy(criterion -> assertThat(criterion.getCondition()).startsWith("product_category_id"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Long>> idsCaptor = ArgumentCaptor.forClass((Class) List.class);
        verify(indexSyncService).refreshAfterCommit(idsCaptor.capture());
        assertThat(idsCaptor.getValue()).containsExactlyInAnyOrder(7L, 41L);
    }

    @Test
    @DisplayName("批175 判据④：源下 0 商品（= 回放终态）⇒ 返回 0、不抛、⛔ 不许再发 UPDATE（幂等）")
    void emptySourceIsASuccessfulNoOp() {
        PmsProductCategory target = new PmsProductCategory();
        target.setId(3L);
        target.setName("华为");
        when(productCategoryMapper.selectByPrimaryKey(3L)).thenReturn(target);
        when(productMapper.selectByExample(any())).thenReturn(List.of());

        assertThat(service.transferProductCategory(6L, 3L)).isZero();

        verify(productMapper, never()).updateByExampleSelective(any(), any());
        verify(indexSyncService, never()).refreshAfterCommit(anyList());
    }
}
