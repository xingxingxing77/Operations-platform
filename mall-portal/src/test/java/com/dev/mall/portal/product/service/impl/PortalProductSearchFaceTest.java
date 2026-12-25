package com.dev.mall.portal.product.service.impl;

import com.dev.mall.portal.product.service.impl.PmsPortalProductServiceImpl;

import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsProductExample;
import com.dev.mall.portal.product.controller.PmsPortalProductController;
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
 * 门户商品搜索接口的查询条件与分页默认值（不起 Spring 容器，只 mock 一个 mapper）。
 *
 * <p>覆盖三点：
 * <ul>
 *   <li>上架过滤：DB 搜索必须同时带 {@code delete_status = 0} 与 {@code publish_status = 1}，与 ES 检索路径
 *       （{@code EsProductDao.xml:41}）保持一致——漏掉 publish_status 时未上架商品会带价可见；</li>
 *   <li>LIKE 转义：keyword 里的 {@code %}、{@code _}、{@code \} 必须转义，否则 {@code keyword=%} 等于取消筛选
 *       并触发全表扫描（订单号 keyword 早已同样处理，这里是同一规则）；首尾空白先裁掉；
 *       keyword 为 null/空串/纯空白时不拼 name like 条件；</li>
 *   <li>分页默认值：门户搜索全链路 1 基（PageHelper + 入参守卫），控制器 pageNum 默认值必须是 1，
 *       曾默认 0 会让省参请求经 PageHelper 查出空页。</li>
 * </ul>
 *
 * <p>断言落在真正提交给 mapper 的 {@code PmsProductExample} 上（条件与 LIKE 值）；真库行为验证在 {@code PortalSearchFaceIT}。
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

    // ── 上架状态过滤：delete_status + publish_status ─────────────────────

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

    // ── LIKE 通配符转义 ─────────────────────────────────────────────────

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

    // ── pageNum 默认值 ───────────────────────────────────────────────────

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
