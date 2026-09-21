package com.dev.mall.common.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分页/批量入参守卫单测：不需要任何中间件，随 mvn test 默认可跑
 */
class RequestParamGuardInterceptorTest {

    private final RequestParamGuardInterceptor guard = new RequestParamGuardInterceptor(100, 200);

    @Test
    void normalPagingPasses() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/product/list");
        request.addParameter("pageNum", "2");
        request.addParameter("pageSize", "20");
        assertTrue(guard.preHandle(request, new MockHttpServletResponse(), null));
    }

    @Test
    void oversizedPageSizeIsRejectedWithCommonResultBody() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/product/list");
        request.addParameter("pageSize", "100000");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(guard.preHandle(request, response, null));

        assertEquals(200, response.getStatus());
        assertTrue(response.getContentType().contains("UTF-8"), response.getContentType());
        String body = response.getContentAsString();
        assertTrue(body.contains("\"code\":404"), body);
        assertTrue(body.contains("pageSize"), body);
    }

    @Test
    void pageBelowOneIsRejected() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/order/list");
        request.addParameter("pageNum", "0");
        assertFalse(guard.preHandle(request, new MockHttpServletResponse(), null));
    }

    @Test
    void commaJoinedIdsCountAgainstTheLimit() throws Exception {
        StringBuilder many = new StringBuilder();
        for (long i = 1; i <= 201; i++) {
            many.append(i).append(',');
        }
        MockHttpServletRequest manyRequest = new MockHttpServletRequest("POST", "/role/delete");
        manyRequest.addParameter("ids", many.substring(0, many.length() - 1));
        assertFalse(guard.preHandle(manyRequest, new MockHttpServletResponse(), null));

        MockHttpServletRequest fewRequest = new MockHttpServletRequest("POST", "/role/delete");
        fewRequest.addParameter("ids", "1,2,3");
        assertTrue(guard.preHandle(fewRequest, new MockHttpServletResponse(), null));
    }

    @Test
    void repeatedIdsCountAgainstTheLimit() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/product/deleteBatch");
        for (int i = 0; i < 201; i++) {
            request.addParameter("ids", String.valueOf(i));
        }
        assertFalse(guard.preHandle(request, new MockHttpServletResponse(), null));
    }

    @Test
    void nonNumericPageSizeIsLeftToArgumentBinding() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/product/list");
        request.addParameter("pageSize", "abc");
        assertTrue(guard.preHandle(request, new MockHttpServletResponse(), null));
    }
}
