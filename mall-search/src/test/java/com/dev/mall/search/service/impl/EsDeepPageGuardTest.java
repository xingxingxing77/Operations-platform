package com.dev.mall.search.service.impl;

import com.dev.mall.common.exception.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 批115（审查修复）：ES 结果窗口守卫（{@code from+size ≤ 10000}）。
 *
 * <p>三个入口共用 {@code guardedPageable}：3 参 search / 8 参 search / recommend；
 * {@code /aiSearch} 的回落走 8 参入口，一并受保护。
 *
 * <p>零容器：守卫在触碰 ES/仓储之前抛，所以 {@code new} 出来的裸 service 就能测
 *（改前这三发都会走到仓储/ES 才炸：单测里就是 NPE，真链路上是裸 HTTP 500）。
 */
class EsDeepPageGuardTest {

    private final EsProductServiceImpl service = new EsProductServiceImpl();

    @Test
    @DisplayName("批115 判据：三个入口的深翻页都在触 ES 前转成业务失败（改前守不住）")
    void deepPagesFailBeforeTouchingEs() {
        assertThatThrownBy(() -> service.search("手机", 101, 100))
                .as("3 参 search（走 repository）").isInstanceOf(ApiException.class)
                .hasMessageContaining("翻页过深");
        assertThatThrownBy(() -> service.search("手机", null, null, 101, 100, 0, null, null))
                .as("8 参 search（C 端主口 + /aiSearch 回落共用的那条）").isInstanceOf(ApiException.class)
                .hasMessageContaining("翻页过深");
        assertThatThrownBy(() -> service.recommend(1L, 200, 100))
                .as("recommend（匿名白名单口）").isInstanceOf(ApiException.class)
                .hasMessageContaining("翻页过深");
    }

    @Test
    @DisplayName("批115 边界：from+size 恰好 10000 放行、10001 起拒（与真实 ES 的 max_result_window 对齐）")
    void boundaryIsAlignedWithEsWindow() {
        assertThat(EsProductServiceImpl.guardedPageable(0, 100)).as("首页").isNotNull();
        assertThat(EsProductServiceImpl.guardedPageable(99, 100)).as("9900+100=10000，恰好踩在放行线上").isNotNull();
        assertThatThrownBy(() -> EsProductServiceImpl.guardedPageable(100, 100))
                .as("10000+100=10100，第一格越界").isInstanceOf(ApiException.class)
                .hasMessageContaining("翻页过深");
    }
}