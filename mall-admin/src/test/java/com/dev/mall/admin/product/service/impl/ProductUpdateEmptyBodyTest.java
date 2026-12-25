package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.service.impl.PmsProductServiceImpl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.product.dto.PmsProductParam;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsSkuStock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证商品更新的「空提交提前拒绝」（纯 mock 单元测试）。
 *
 * <p>要防的问题：MBG 的 {@code updateByPrimaryKeySelective} 在所有列都是 null 时生成
 * {@code update pms_product where id = ?}（没有 SET 子句）⇒ MySQL 语法错误 ⇒ 对外 500。
 *
 * <p>两条断言：只带 id 的请求要在进入写路径之前被拒绝；只带关联列表（那 7 个 List 不是
 * {@code pms_product} 的列）的请求同样被拒绝。正向对照在真库侧，见
 * {@code ProductOperateLogWriteIT}：只提交 {@code name} 的正常更新必须照常成功，
 * 两边合起来才说明这条提前拒绝没有把正常更新一起挡掉。
 */
class ProductUpdateEmptyBodyTest {

    private static final long PID = 7L;

    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);
    private final PmsProductServiceImpl service = new PmsProductServiceImpl();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        PmsProduct live = new PmsProduct();
        live.setId(PID);
        live.setDeleteStatus(0);
        when(productMapper.selectByPrimaryKey(PID)).thenReturn(live);
    }

    private PmsProductParam idOnly() {
        PmsProductParam p = new PmsProductParam();
        p.setId(PID);
        return p;
    }

    @Test
    @DisplayName("批194 判据①：只带 id 的 body ⇒ 写路径之前就被拒（不是让 MBG 生成没有 SET 的 SQL）")
    void idOnlyBodyIsRejectedBeforeAnyWrite() {
        assertThatThrownBy(() -> service.update(PID, idOnly()))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("没有任何商品字段要更新");
        verify(productMapper, never()).updateByPrimaryKeySelective(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("批194 判据②：只带关联列表的 body 同样被拒（那 7 个 List 不是 pms_product 的列）")
    void listOnlyBodyIsRejectedToo() {
        PmsProductParam p = idOnly();
        PmsSkuStock sku = new PmsSkuStock();
        sku.setId(1L);
        p.setSkuStockList(List.of(sku));

        assertThatThrownBy(() -> service.update(PID, p))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("没有任何商品字段要更新");
        verify(productMapper, never()).updateByPrimaryKeySelective(org.mockito.ArgumentMatchers.any());
    }
}
