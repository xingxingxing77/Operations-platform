package com.dev.mall.portal.service.impl;

import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsProductExample;
import com.dev.mall.portal.controller.PmsPortalProductController;
import com.github.pagehelper.PageHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.RequestParam;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentCaptor;

/**
 * 批341 · 门户搜索口两件（台账 `plan/09` §6 A 段 11/12 行）+ pageNum 默认值一格（E 段基线）。
 *
 * <p>① A11：改前门户 DB 搜索只过 {@code delete_status} ⇒ 未上架商品带价可见；ES 那条路
 * （{@code EsProductDao.xml:41}）早就是 {@code delete_status = 0 and publish_status = 1}。
 * <p>② A12：keyword 不转义 {@code %}/{@code _} ⇒ {@code keyword=%} 等于「取消筛选」+ 全表扫描
 * （同批247 已给订单号 keyword 转过，这里漏）。
 * <p>④ E 段：门户 1 基（PageHelper + 入参守卫），但控制器默认值曾是 0 ⇒ 省参调用经 PageHelper 打空页。
 *
 * <p>零容器：只 stub 一枚 mapper，判据落在**真正提交给 mapper 的 Example** 上（条件与 LIKE 值），
 * 行为面的真库证明在 {@code PortalSearchFaceIT}。
 */
class PortalProductSearchFaceTest {

    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);
    private final PmsPortalProductServiceImpl service = new PmsPortalProductServiceImpl();

    PortalProductSearchFaceTest() {
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        when(productMapper.selectByExample(any(PmsProductExample.class))).thenReturn(List.of());
    }

    @AfterEach
    void clearPage() {
        // search() 里 PageHelper.startPage 会留 ThreadLocal；单测里没有 MyBatis 消费它，手动清干净
        PageHelper.clearPage();
    }

    /** 跑一次 search 并把真正提交给 mapper 的 Example 抓回来 */
    private PmsProductExample captured(String keyword) {
        clearInvocations(productMapper);
        service.search(keyword, null, null, 1, 5, 0, null, null);
        ArgumentCaptor<PmsProductExample> captor = ArgumentCaptor.forClass(PmsProductExample.class);
        verify(productMapper).selectByExample(captor.capture());
        return captor.getValue();
    }

    private static Map<String, Object> conditionsOf(PmsProductExample example) {
        Map<String, Object> map = new HashMap<>();
        for (PmsProductExample.Criterion criterion : example.getOredCriteria().get(0).getAllCriteria()) {
            map.put(criterion.getCondition(), criterion.getValue());
        }
        return map;
    }

    // ── A11：publish_status 过滤 ─────────────────────────────────────────

    @Test
    @DisplayName("A11：搜索条件同时钉 delete_status=0 与 publish_status=1（与 ES 口径一致）")
    void searchFiltersUnpublished() {
        Map<String, Object> conditions = conditionsOf(captured(null));

        assertThat(conditions).containsEntry("delete_status =", 0);
        assertThat(conditions).containsEntry("publish_status =", 1);
    }

    @Test
    @DisplayName("A11 阳性对照：mapper 命中的行照原样透传（条件提交了也得真的读出来）")
    void searchPassesThroughMapperRows() {
        PmsProduct hit = new PmsProduct();
        hit.setId(26L);
        when(productMapper.selectByExample(any(PmsProductExample.class))).thenReturn(List.of(hit));

        assertThat(service.search(null, null, null, 1, 5, 0, null, null))
                .extracting(PmsProduct::getId).containsExactly(26L);
    }

    // ── A12：通配符转义 ─────────────────────────────────────────────────

    @Test
    @DisplayName("A12：keyword=% ⇒ LIKE 值是 %\\%%（字面量），不是 %%%（全表命中）")
    void percentIsEscaped() {
        assertThat(conditionsOf(captured("%")).get("name like")).isEqualTo("%\\%%");
    }

    @Test
    @DisplayName("A12：keyword=_ ⇒ LIKE 值是 %\\_%（字面量），不许当任意单字符")
    void underscoreIsEscaped() {
        assertThat(conditionsOf(captured("_")).get("name like")).isEqualTo("%\\_%");
    }

    @Test
    @DisplayName("A12：反斜杠自己先转（否则输入 \\% 会和后补的转义符串成另一个转义）")
    void backslashIsEscapedFirst() {
        assertThat(conditionsOf(captured("a\\b")).get("name like")).isEqualTo("%a\\\\b%");
    }

    @Test
    @DisplayName("A12：首尾空白裁掉再拼 LIKE（同批247 形状）")
    void keywordIsTrimmed() {
        assertThat(conditionsOf(captured("  保温杯  ")).get("name like")).isEqualTo("%保温杯%");
    }

    @Test
    @DisplayName("A12 阳性对照：普通关键词照常拼 %关键词%（没把每条搜索都弄成零命中）")
    void plainKeywordKeepsSubstringSemantics() {
        assertThat(conditionsOf(captured("小米")).get("name like")).isEqualTo("%小米%");
    }

    @Test
    @DisplayName("A12 边界：keyword 为 null/空串/纯空白 ⇒ 不拼 name like 条件，绝不拼出 %%")
    void blankKeywordAddsNoCondition() {
        assertThat(conditionsOf(captured(null))).doesNotContainKey("name like");
        assertThat(conditionsOf(captured(""))).doesNotContainKey("name like");
        assertThat(conditionsOf(captured("   "))).doesNotContainKey("name like");
    }

    // ── ④ pageNum 默认值（E 段基线） ─────────────────────────────────────

    @Test
    @DisplayName("④ pageNum：门户 search 的默认值是 1（1 基）；改前 0 会被 PageHelper 打成空页")
    void controllerDefaultPageNumIsOne() throws Exception {
        var method = PmsPortalProductController.class.getMethod("search",
                String.class, Long.class, Long.class, Integer.class, Integer.class, Integer.class,
                BigDecimal.class, BigDecimal.class);

        RequestParam pageNum = method.getParameters()[3].getAnnotation(RequestParam.class);

        assertThat(pageNum.defaultValue())
                .as("门户全程 1 基（PageHelper + 入参守卫「pageNum 必须从 1 开始」）；ES 侧 0 基是另一侧语义，两个前端各自换算")
                .isEqualTo("1");
    }
}
