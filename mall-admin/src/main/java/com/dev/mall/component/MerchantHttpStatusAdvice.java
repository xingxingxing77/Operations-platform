package com.dev.mall.component;

import com.dev.mall.common.api.CommonResult;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * 商家面响应的 HTTP 状态码映射：路径以 {@code /merchant/} 开头且 body code 在 400~599 时，
 * HTTP 状态取同值（401/403/404/409 等），让前端和调用方可以程序化判别。
 *
 * <p>与 {@code OpsHttpStatusAdvice} 同形，但只作用于商家前缀；平台/会员面的既有响应信封不动。
 * 不限定 basePackages：业务异常由 {@code GlobalExceptionHandler} 统一返回 CommonResult，
 * 限定控制器包时抛异常的响应不会经过本建议，404/403 仍会以 HTTP 200 写出。成功响应（code=200）原样返回。
 */
@ControllerAdvice
public class MerchantHttpStatusAdvice implements ResponseBodyAdvice<Object> {

    static final String MERCHANT_PREFIX = "/merchant/";

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
                                  Class<? extends HttpMessageConverter<?>> selectedConverterType,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        if (!(body instanceof CommonResult<?> result)) {
            return body;
        }
        String path = request.getURI().getPath();
        if (path == null || !path.startsWith(MERCHANT_PREFIX)) {
            return body;
        }
        long code = result.getCode();
        if (code >= 400 && code <= 599) {
            response.setStatusCode(HttpStatus.valueOf((int) code));
        }
        return body;
    }
}
