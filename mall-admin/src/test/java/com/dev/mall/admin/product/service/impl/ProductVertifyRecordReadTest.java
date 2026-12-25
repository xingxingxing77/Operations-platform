package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.service.impl.PmsProductServiceImpl;

import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.PmsProductVertifyRecordMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsProductVertifyRecord;
import com.dev.mall.model.PmsProductVertifyRecordExample;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商品审核（核验）记录只读接口的测试。无容器：两个 mapper 全部用 mock。
 *
 * <p>验证三件事：
 * ① 先确认商品存在，再查记录子表 —— 商品不存在时返回空列表，且一次都不调用子表 mapper。
 * （同类接口 {@code listByProduct} 曾漏掉这一步，查不存在的 id 会抛 NPE 变成 HTTP 500。）
 * ② 过滤条件与排序必须真的进入 {@code Example} 查询对象 —— 少一条过滤就等于把全库的审核记录返回给前端。
 * ③ 查询结果原样透传：不截断、不改写、不重排。
 */
class ProductVertifyRecordReadTest {

    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);
    private final PmsProductVertifyRecordMapper vertifyRecordMapper = mock(PmsProductVertifyRecordMapper.class);
    private final PmsProductServiceImpl service = new PmsProductServiceImpl();

    ProductVertifyRecordReadTest() {
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "vertifyRecordMapper", vertifyRecordMapper);
    }

    @Test
    @DisplayName("批173 判据①：商品不存在 ⇒ 空表，且⛔ 一次都不去查核验记录（先判存在再查子表）")
    void unknownProductShortCircuitsBeforeTheChildQuery() {
        when(productMapper.selectByPrimaryKey(424242L)).thenReturn(null);

        assertThat(service.listVertifyRecords(424242L)).isEmpty();

        verify(vertifyRecordMapper, never()).selectByExample(any());
    }

    @Test
    @DisplayName("批173 判据②：Example 里必须同时带「product_id 等值」和「create_time desc」，⛔ 少一条就是错口径")
    void queryCarriesTheProductFilterAndTheNewestFirstOrder() {
        when(productMapper.selectByPrimaryKey(27L)).thenReturn(new PmsProduct());
        when(vertifyRecordMapper.selectByExample(any())).thenReturn(List.of());

        service.listVertifyRecords(27L);

        ArgumentCaptor<PmsProductVertifyRecordExample> captor =
                ArgumentCaptor.forClass(PmsProductVertifyRecordExample.class);
        verify(vertifyRecordMapper).selectByExample(captor.capture());
        PmsProductVertifyRecordExample example = captor.getValue();

        assertThat(example.getOrderByClause()).isEqualTo("create_time desc");
        assertThat(example.getOredCriteria()).hasSize(1);
        assertThat(example.getOredCriteria().get(0).getAllCriteria())
                .as("必须按商品过滤（少了这条就是把整库记录返回）")
                .anySatisfy(criterion -> assertThat(criterion.getCondition()).startsWith("product_id"));
    }

    @Test
    @DisplayName("批173 判据③：mapper 返回几条就回几条（正向对照，⛔ 不截断不改写）")
    void recordsPassThroughUntouched() {
        PmsProductVertifyRecord first = new PmsProductVertifyRecord();
        first.setDetail("核验通过");
        PmsProductVertifyRecord second = new PmsProductVertifyRecord();
        second.setDetail("核验驳回");
        when(productMapper.selectByPrimaryKey(27L)).thenReturn(new PmsProduct());
        when(vertifyRecordMapper.selectByExample(any())).thenReturn(List.of(first, second));

        List<PmsProductVertifyRecord> got = service.listVertifyRecords(27L);

        assertThat(got).containsExactly(first, second);
    }
}
