package com.dev.mall.service.impl;

import com.dev.mall.dao.PmsSkuStockDao;
import com.dev.mall.dto.PmsProductParam;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.service.ProductIndexSyncService;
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
 * 批350 · 「>100 SKU 的商品建得进、改不动」的商品化收尾（批349 现证的那条同族新账）。
 *
 * <p>批349 现证：`create()` 没有 SKU 数上限门，而这把门只在 `update()` 侧（`validateSkuStockUpdate`）——
 * 于是 105 个规格组合的商品建得进来、之后商品编辑页整单保存恒被同一把门拒。本类钉 create 侧补上后的形状：
 * <b>101 条在任何写之前拒</b>（{@code verifyNoInteractions} 就是「排在任何写之前」的承重断言）、
 * <b>100 条过门并真走到写</b>（阳性对照 —— 没有它，「101 被拒」也可能是「create 压根没实现」）。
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
        // 🔴 「排在任何写之前」的承重断言：三个 mock 一个都不许被碰（含 ES 同步那一发）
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
