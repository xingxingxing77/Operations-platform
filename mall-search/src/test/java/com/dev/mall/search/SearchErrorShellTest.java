package com.dev.mall.search;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.common.exception.GlobalExceptionHandler;
import com.dev.mall.search.controller.EsProductController;
import com.dev.mall.search.service.impl.EsProductServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P-28：搜索侧的业务校验要回成全站那一层壳（HTTP 200 + {@code code:500} + message），不是裸 HTTP 500 白标体。
 *
 * <p>起点是 09-26 PC 前端联调的一手读数：{@code /esProduct/search?minPrice=100&maxPrice=10} 回的是
 * {@code {"timestamp":...,"status":500}} 那种 Boot 默认体 —— 前端读不到 {@code message}，用户只看到「请求错误」，
 * 而「区间写反」和「ES 挂了」在响应上长得一模一样。根因不是校验没写（{@link EsProductServiceImpl#search}
 * 第一句就是 {@code Asserts.fail}），是这个模块的启动类只扫 {@code com.dev.mall.search}，
 * mall-common 里那枚 {@link GlobalExceptionHandler} 从来没被登记过。
 *
 * <p>三条用例各管一个失效面，缺一条就能悄悄退回 500：真实抛法（{@code ApiException}）、advice 的映射、
 * advice 在不在启动类的 {@code @Import} 清单里。故意不起 Spring 上下文 —— 这三条都不需要。
 */
class SearchErrorShellTest {

    private static final String BAD_RANGE = "/esProduct/search";

    /** 服务不 mock：价格校验是 {@code search()} 的第一段，撞不到 ES 客户端，所以走的是真家伙。 */
    private EsProductController controller() {
        EsProductController controller = new EsProductController();
        ReflectionTestUtils.setField(controller, "esProductService", new EsProductServiceImpl());
        return controller;
    }

    /** {@code min>max} ⇒ 命中 {@code EsProductServiceImpl:140} 那条校验。 */
    private MockHttpServletRequestBuilder badRange() {
        return get(BAD_RANGE).param("minPrice", "100").param("maxPrice", "10");
    }

    @Test
    @DisplayName("P-28 判据：反区间回 HTTP 200 + code:500 + 那句人话")
    void badPriceRangeComesBackAsBusinessShell() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        mockMvc.perform(badRange())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("价格区间不合法"));
    }

    @Test
    @DisplayName("P-28 反证：同一请求没有那枚 advice 就是裸抛 ⇒ 上面那条绿的确实是 advice 给的")
    void sameRequestWithoutAdviceEscapesRaw() {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller()).build();
        assertThatThrownBy(() -> mockMvc.perform(badRange()))
                .hasRootCauseInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("批115：深翻页（pageNum×pageSize 超 ES 结果窗口）也走业务失败壳，不是裸 500")
    void deepPageComesBackAsBusinessShell() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        mockMvc.perform(get(BAD_RANGE).param("pageNum", "101").param("pageSize", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("翻页过深")));
    }

    @Test
    @DisplayName("P-28 落点：advice 在启动类的 @Import 清单里（本模块不扫 com.dev.mall，漏登记就不生效）")
    void searchAppImportsTheGlobalExceptionHandler() {
        Import imported = MallSearchApplication.class.getAnnotation(Import.class);
        assertThat(imported).as("启动类没有 @Import 就意味着本模块的 common Bean 全不生效").isNotNull();
        assertThat(List.of(imported.value())).contains(GlobalExceptionHandler.class);
    }
}
