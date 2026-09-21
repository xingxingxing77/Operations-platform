package com.dev.mall.common.web;

import com.dev.mall.common.api.CommonResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 列表分页与批量入参的下上界守卫（T-29、T-30）。
 * 只读 query/form 参数（本仓的分页与 ids 一律走 @RequestParam，不放 JSON body），
 * 因此一处拦截即可覆盖各服务的同类接口，不必在 29 个 startPage 调用点上各补一遍。
 */
public class RequestParamGuardInterceptor implements HandlerInterceptor {
    private static final Logger LOGGER = LoggerFactory.getLogger(RequestParamGuardInterceptor.class);

    private final int maxPageSize;
    private final int maxBatchIds;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public RequestParamGuardInterceptor(int maxPageSize, int maxBatchIds) {
        this.maxPageSize = maxPageSize;
        this.maxBatchIds = maxBatchIds;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        String pageSize = request.getParameter("pageSize");
        if (pageSize != null) {
            int size = parseInt(pageSize);
            if (size < 1 || size > maxPageSize) {
                return reject(request, response, "pageSize 必须在 1~" + maxPageSize + " 之间");
            }
        }
        String pageNum = request.getParameter("pageNum");
        if (pageNum != null && parseInt(pageNum) < 1) {
            return reject(request, response, "pageNum 必须从 1 开始");
        }
        String[] ids = request.getParameterValues("ids");
        if (ids != null && countIds(ids) > maxBatchIds) {
            return reject(request, response, "单次批量操作最多 " + maxBatchIds + " 条");
        }
        return true;
    }

    /**
     * Spring 会把 ids=1,2,3 绑成三个元素的 List，所以只数 parameter 个数会被逗号拼串绕过。
     */
    private int countIds(String[] values) {
        int total = 0;
        for (String value : values) {
            for (String part : value.split(",")) {
                if (!part.trim().isEmpty()) {
                    total++;
                }
            }
        }
        return total;
    }

    private int parseInt(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            // 非数字交给业务侧的类型绑定去报错，这里不做二次判断
            return 1;
        }
    }

    private boolean reject(HttpServletRequest request, HttpServletResponse response, String message) throws IOException {
        LOGGER.warn("入参守卫拦截 uri={} message={}", request.getRequestURI(), message);
        // 显式按 UTF-8 写字节：不依赖 JVM 默认字符集（B2 实测过网关响应体在 GBK 环境下会乱码）
        response.setStatus(HttpServletResponse.SC_OK);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(CommonResult.validateFailed(message)));
        return false;
    }
}
