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
 * 搜索接口的错误响应格式测试：业务校验失败要返回全站统一的响应壳（HTTP 200 + {@code code:500} + message），
 * 而不是 Spring Boot 默认的裸 HTTP 500 错误体。
 *
 * <p>问题来自 PC 前端联调时的实测：{@code /esProduct/search?minPrice=100&maxPrice=10} 返回的是
 * {@code {"timestamp":...,"status":500}} 这种默认体，前端读不到 {@code message}，用户只看到"请求错误"，
 * 无法区分"价格区间写反"和"ES 服务故障"这两种情况。校验本身是有的
 * （{@link EsProductServiceImpl#search} 第一段就调用 {@code Asserts.fail}），根因是 mall-search 的启动类
 * 只扫描 {@code com.dev.mall.search}，mall-common 里的 {@link GlobalExceptionHandler} 从未被注册。
 *
 * <p>用例分别覆盖三个失效点，缺任何一环都会悄悄退回裸 500：校验是否真的抛出 {@code ApiException}、
 * 异常处理器能否把它映射成统一响应壳、处理器是否出现在启动类的 {@code @Import} 清单里。
 * 都故意不起 Spring 上下文 —— 这三项验证不需要。
 */
class SearchErrorShellTest {

    private static final String BAD_RANGE = "/esProduct/search";

    /** 这里不 mock 服务：价格区间校验在 {@code search()} 的第一段执行，还触及不到 ES 客户端，所以直接用真实实现。 */
    private EsProductController controller() {
        EsProductController controller = new EsProductController();
        ReflectionTestUtils.setField(controller, "esProductService", new EsProductServiceImpl());
        return controller;
    }

    /** 构造 {@code minPrice} 大于 {@code maxPrice} 的请求，用于触发服务层的价格区间校验。 */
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
