package com.dev.mall.service.impl;

import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsProductExample;
import com.github.pagehelper.Page;
import com.github.pagehelper.PageHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批345 · E 段复核（后端 E11）：{@code /product/simpleList} 的下拉查询封顶。
 *
 * <p>改前 {@code list(keyword)} 无分页无上限（关键词为空/打宽时整表返回）——它是后台下拉框的口，
 * 一次全表搬运。现在 {@code PageHelper.startPage(1, 50)} + {@code orderBy id desc}
 * （新商品优先，且顺序确定）。判据借 PageHelper 的 ThreadLocal 直接读回"提交给分页器的口径"
 * （mapper 是替身、不消费分页器 ⇒ 调用后仍在，查完清）。
 */
class PmsProductSimpleListCapTest {

    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);
    private final PmsProductServiceImpl service = new PmsProductServiceImpl();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        when(productMapper.selectByExample(any(PmsProductExample.class))).thenReturn(List.of());
    }

    @AfterEach
    void clearPage() {
        PageHelper.clearPage();
    }

    @Test
    @DisplayName("E段-批345：simpleList 封顶 50 条 + id desc（改前无分页 ⇒ 整表返回）")
    void keywordQueryIsCapped() {
        service.list("小米");

        Page<?> page = PageHelper.getLocalPage();
        assertThat(page).as("没起分页 ⇒ 上限没生效").isNotNull();
        assertThat(page.getPageNum()).isEqualTo(1);
        assertThat(page.getPageSize()).isEqualTo(50);

        ArgumentCaptor<PmsProductExample> captor = ArgumentCaptor.forClass(PmsProductExample.class);
        verify(productMapper).selectByExample(captor.capture());
        assertThat(captor.getValue().getOrderByClause())
                .as("封顶必须配确定顺序，否则'取前 50 条'取的是哪 50 条不可复现").isEqualTo("id desc");
    }

    @Test
    @DisplayName("E段-批345：空关键词同封顶（下拉默认态也不能整表搬）")
    void blankKeywordIsCappedToo() {
        service.list("");

        assertThat(PageHelper.getLocalPage()).isNotNull();
        assertThat(PageHelper.getLocalPage().getPageSize()).isEqualTo(50);
    }
}
