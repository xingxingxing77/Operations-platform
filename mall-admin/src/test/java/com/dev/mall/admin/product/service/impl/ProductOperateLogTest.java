package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.service.impl.PmsProductServiceImpl;

import com.dev.mall.admin.product.dto.PmsProductParam;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.PmsProductOperateLogMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsProductOperateLog;
import com.dev.mall.model.PmsProductOperateLogExample;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 商品更新操作日志的写入与读取规则（纯 Mockito 单测，不起 Spring 容器）。
 *
 * <p>被保护的行为：更新商品时，只有原价/售价/赠送积分/积分使用上限四个维度真的变化才记一条操作日志。
 * 关键约束：四维都没变（含全 null）时不记行——每次 update 都记会让这张对账表迅速失去意义；
 * BigDecimal 用 compareTo 判等，2.00 与 2.0 是同一个价，scale 不同不算变化；
 * 请求参数未提交的维度（null）走 selective 更新、根本不会写库，同样不算变化；
 * 取不到登录会话时操作人兜底为 "system"，保证每条日志都有可对账的操作人；
 * 读侧先确认商品存在（不存在直接返回空列表、不查日志表），查询按 product_id 等值过滤、create_time 倒序，结果原样透传。
 */
class ProductOperateLogTest {

    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);
    private final PmsProductOperateLogMapper operateLogMapper = mock(PmsProductOperateLogMapper.class);
    private final PmsProductServiceImpl service = new PmsProductServiceImpl();

    ProductOperateLogTest() {
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "productOperateLogMapper", operateLogMapper);
    }

    private PmsProduct productWith(BigDecimal originalPrice, BigDecimal price, Integer giftPoint, Integer usePointLimit) {
        PmsProduct p = new PmsProduct();
        p.setId(27L);
        p.setOriginalPrice(originalPrice);
        p.setPrice(price);
        p.setGiftPoint(giftPoint);
        p.setUsePointLimit(usePointLimit);
        return p;
    }

    @Test
    @DisplayName("批178 判据①：四维都没变（含全 null）⇒ buildOperateLog 回 null，⛔ 不记噪声行")
    void unchangedProductProducesNoLog() {
        PmsProduct oldP = productWith(new BigDecimal("100"), new BigDecimal("80"), 10, 5);
        PmsProductParam newP = new PmsProductParam();
        newP.setOriginalPrice(new BigDecimal("100"));
        newP.setPrice(new BigDecimal("80"));
        newP.setGiftPoint(10);
        newP.setUsePointLimit(5);

        assertThat(service.buildOperateLog(oldP, newP, "admin")).isNull();
    }

    @Test
    @DisplayName("批178 判据②：scale 不同值相同（2.00 vs 2.0）⇒ 算没变；真变 ⇒ 行里 old/new 两对值正确")
    void scaleIsNotAChangeButRealChangeIs() {
        PmsProduct oldP = productWith(new BigDecimal("2.00"), new BigDecimal("80"), 10, 5);
        PmsProductParam scaleOnly = new PmsProductParam();
        scaleOnly.setOriginalPrice(new BigDecimal("2.0"));
        scaleOnly.setPrice(new BigDecimal("80"));
        scaleOnly.setGiftPoint(10);
        scaleOnly.setUsePointLimit(5);
        assertThat(service.buildOperateLog(oldP, scaleOnly, "admin"))
                .as("2.00 与 2.0 是同一个价（compareTo 判等），⛔ scale 不是变化")
                .isNull();

        PmsProductParam changed = new PmsProductParam();
        changed.setOriginalPrice(new BigDecimal("3.00"));
        changed.setPrice(new BigDecimal("60"));
        changed.setGiftPoint(10);
        changed.setUsePointLimit(5);
        PmsProductOperateLog log = service.buildOperateLog(oldP, changed, "admin");
        assertThat(log).isNotNull();
        assertThat(log.getPriceOld()).isEqualByComparingTo("2.00");
        assertThat(log.getPriceNew()).isEqualByComparingTo("3.00");
        assertThat(log.getSalePriceOld()).isEqualByComparingTo("80");
        assertThat(log.getSalePriceNew()).isEqualByComparingTo("60");
        assertThat(log.getGiftPointOld()).isEqualTo(10);
        assertThat(log.getGiftPointNew()).isEqualTo(10);
    }

    @Test
    @DisplayName("批178 判据③：param 没提交的维度（null）＝ selective 不会更新它 ⇒ 不算变化（摘短路会记假变化行）")
    void unsubmittedDimensionIsNotAChange() {
        PmsProduct oldP = productWith(new BigDecimal("100"), new BigDecimal("80"), 10, 5);
        PmsProductParam newP = new PmsProductParam(); // 四维全 null = 表单没提交这些列
        newP.setName("只改了个名字");

        assertThat(service.buildOperateLog(oldP, newP, "admin"))
                .as("selective 更新不碰 null 列 ⇒ 无变化、不记行")
                .isNull();
    }

    @Test
    @DisplayName("批178 判据④：无 Sa-Token 会话上下文 ⇒ 操作人兜底 system（系统内调用也要有可对账的操作人）")
    void operatorFallsBackToSystem() {
        PmsProduct oldP = productWith(new BigDecimal("100"), new BigDecimal("80"), 10, 5);
        PmsProductParam changed = new PmsProductParam();
        changed.setOriginalPrice(new BigDecimal("3.00"));

        PmsProductOperateLog log = service.buildOperateLog(oldP, changed, service.currentOperator());

        assertThat(log).isNotNull();
        assertThat(log.getOperateMan()).isEqualTo("system");
    }

    @Test
    @DisplayName("批178 判据⑤：读侧——商品不存在 ⇒ 空表且一次都不查子表（批115/173 同族教训）")
    void unknownProductShortCircuitsBeforeChildQuery() {
        when(productMapper.selectByPrimaryKey(424242L)).thenReturn(null);

        assertThat(service.listOperateLogs(424242L)).isEmpty();

        verifyNoInteractions(operateLogMapper);
    }

    @Test
    @DisplayName("批178 判据⑥：读侧——Example 带 product_id 等值 + create_time 倒序 + 结果原样透传")
    void readCarriesEqualityOrderAndPassThrough() {
        when(productMapper.selectByPrimaryKey(27L)).thenReturn(new PmsProduct());
        PmsProductOperateLog row = new PmsProductOperateLog();
        row.setPriceOld(new BigDecimal("100"));
        when(operateLogMapper.selectByExample(any())).thenReturn(List.of(row));

        List<PmsProductOperateLog> got = service.listOperateLogs(27L);

        assertThat(got).containsExactly(row);
        ArgumentCaptor<PmsProductOperateLogExample> captor =
                ArgumentCaptor.forClass(PmsProductOperateLogExample.class);
        verify(operateLogMapper).selectByExample(captor.capture());
        PmsProductOperateLogExample example = captor.getValue();
        assertThat(example.getOrderByClause()).isEqualTo("create_time desc");
        assertThat(example.getOredCriteria().get(0).getAllCriteria())
                .anySatisfy(criterion -> assertThat(criterion.getCondition()).startsWith("product_id"));
        verify(operateLogMapper, never()).selectByPrimaryKey(any());
    }
}
