package com.dev.mall.admin.product.controller;

import com.dev.mall.admin.product.controller.PmsProductController;

import com.dev.mall.common.web.RequestParamGuardInterceptor;
import com.dev.mall.admin.product.service.PmsProductService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 分页参数「绑定 + 守卫」边界的测试（standalone MockMvc，不起任何容器）。
 *
 * <p>验证的疑点：{@code ?pageSize=}（显式空串）会不会 500？守卫的 {@code parseInt("")} 走
 * {@code NumberFormatException} 分支返回 1 放行；若空串经 Spring 绑定变成 {@code null}，
 * 就会一路带到 {@code PageHelper.startPage(pageNum, null)} 的拆箱上炸掉。
 * 各用例共同证明这条猜疑不成立。
 *
 * <p>用 standalone MockMvc 的原因：它使用与生产同一套
 * {@code RequestParamMethodArgumentResolver} / 类型转换器，只有真绑定解析器才能判定
 * "空串到底绑成默认值还是 null"；service 换成 Mockito 桩后，"到达 service 的值"可直接断言，
 * 且不需要容器与中间件。
 *
 * <p>根因（为什么这条猜疑不成立）：Spring 的 {@code @RequestParam} 解析到空串时用
 * {@code defaultValue} 顶替（{@code AbstractNamedValueMethodArgumentResolver} 的
 * {@code "".equals(arg)} 分支），而空白/非数字在类型转换处直接失败成 400 ——
 * 两条路都到不了 {@code null}。
 */
class PmsProductListParamBindingTest {

    private MockMvc mvc;
    private PmsProductService productService;

    @BeforeEach
    void setUp() {
        PmsProductController controller = new PmsProductController();
        productService = mock(PmsProductService.class);
        when(productService.list(any(), any(), any())).thenReturn(List.of());
        ReflectionTestUtils.setField(controller, "productService", productService);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(new RequestParamGuardInterceptor(100, 200))
                .build();
    }

    private MockHttpServletResponse getList(String query) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.get("/product/list" + query))
                .andReturn().getResponse();
    }

    @Test
    void absentParamsUseTheDefaults() throws Exception {
        getList("");
        verify(productService).list(any(), eq(5), eq(1));
    }

    @Test
    void blankParamsFallBackToTheDefaultValueNotToNull() throws Exception {
        // ?pageSize=&pageNum= ⇒ 空串被 defaultValue 顶替 ⇒ 到 service 的是 5/1，而不是 null
        assertThat(getList("?pageSize=&pageNum=").getStatus()).isEqualTo(200);
        verify(productService).list(any(), eq(5), eq(1));
    }

    @Test
    void whitespaceParamFailsAtBindingWith400BeforeTheService() throws Exception {
        // ?pageSize=%20 ⇒ 类型转换失败 ⇒ 400，请求压根到不了控制器（更到不了 PageHelper）
        assertThat(getList("?pageSize=%20").getStatus()).isEqualTo(400);
        verifyNoInteractions(productService);
    }

    @Test
    void nonNumericParamFailsAtBindingWith400BeforeTheService() throws Exception {
        assertThat(getList("?pageSize=abc").getStatus()).isEqualTo(400);
        verifyNoInteractions(productService);
    }

    @Test
    void outOfRangePageSizeIsRejectedByTheGuard() throws Exception {
        MockHttpServletResponse low = getList("?pageSize=0");
        MockHttpServletResponse high = getList("?pageSize=101");
        assertThat(low.getStatus()).isEqualTo(200);
        assertThat(low.getContentAsString()).contains("pageSize 必须在 1~100 之间");
        assertThat(high.getContentAsString()).contains("pageSize 必须在 1~100 之间");
        verifyNoInteractions(productService);
    }

    @Test
    void inRangePageSizeReachesTheService() throws Exception {
        getList("?pageSize=20&pageNum=1");
        verify(productService).list(any(), eq(20), eq(1));
    }
}
