package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.service.impl.PmsProductServiceImpl;

import com.dev.mall.admin.product.dao.PmsSkuStockDao;
import com.dev.mall.admin.product.dto.PmsProductParam;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.admin.product.service.ProductIndexSyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 商品创建侧的 SKU 数量上限校验：修复「超过 100 个 SKU 的商品建得进、改不动」的问题。
 *
 * <p>此前只有更新侧 {@code validateSkuStockUpdate} 有上限校验，{@code create()} 没有 ——
 * 于是 105 个规格组合的商品能创建成功，之后在商品编辑页整单保存时却恒被更新侧校验拒绝。
 * 本类验证创建侧补上同一上限校验后的行为：
 * <b>101 条在任何写之前被拒</b>（{@code verifyNoInteractions} 证明校验先于一切写操作）；
 * <b>100 条通过上限并真正执行写入</b>（正向对照 —— 缺了这条，「101 被拒」也可能只是
 * {@code create()} 压根没写库）。
 */
class PmsProductCreateSkuCapTest {

    @Mock
    private PmsProductMapper productMapper;
    @Mock
    private PmsSkuStockDao skuStockDao;
    @Mock
    private ProductIndexSyncService productIndexSyncService;

    @InjectMocks
    private PmsProductServiceImpl service;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
    }

    private static PmsProductParam paramWithSkus(int count) {
        PmsProductParam param = new PmsProductParam();
        List<PmsSkuStock> skus = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            PmsSkuStock sku = new PmsSkuStock();
            sku.setSkuCode("IT-B350-" + i);
            sku.setPrice(BigDecimal.TEN);
            sku.setStock(1);
            skus.add(sku);
        }
        param.setSkuStockList(skus);
        return param;
    }

    @Test
    @DisplayName("101 条：在任何写之前拒，报文与 update 侧同一条口径（点名上限 100 条）")
    void createRejectsMoreThanHundredSkusBeforeAnyWrite() {
        assertThatThrownBy(() -> service.create(paramWithSkus(101)))
                .hasMessageContaining("单个商品提交的 SKU 数量过多，上限 100 条");
        // 关键断言：校验排在任何写之前，三个 mock（含 ES 同步）一个都不许被调用
        verifyNoInteractions(productMapper, skuStockDao, productIndexSyncService);
    }

    @Test
    @DisplayName("阳性对照：100 条过门并真走到写（商品主行 + SKU 批量插入各发生一次）")
    void hundredSkusPassTheGateAndReachTheWrites() {
        when(productMapper.insertSelective(any(PmsProduct.class))).thenAnswer(inv -> {
            ((PmsProduct) inv.getArgument(0)).setId(660_001L);
            return 1;
        });

        service.create(paramWithSkus(100));

        verify(productMapper).insertSelective(any(PmsProduct.class));
        verify(skuStockDao).insertList(anyList());
    }
}
