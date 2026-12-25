package com.dev.mall.admin.ops.common;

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
 * 把 {@code /ops/**} 的「HTTP 恒为 200、真实状态码放在 body 的 code 字段」改成真实的 HTTP 状态码。
 *
 * <p>为什么用响应建议而不是逐个接口改返回值：ops 面的失败分支分布在五个控制器里，
 * 逐个改会把「body code 即契约」的约定改散；这里统一做一件事 —— body 里的 {@code CommonResult.code}
 * 就是 HTTP 状态码，映射规则集中在这一处。
 *
 * <p>映射规则（只对 {@code /ops/**} 生效；其它路径的响应信封不动）：
 * <ul>
 *   <li>{@code code >= 400}：HTTP 状态码取同值（400/404/409/423/500/503…，用 {@code HttpStatusCode.valueOf}
 *       而不是枚举版 {@link HttpStatus#valueOf}，以容纳不在枚举里的状态码）；</li>
 *   <li>{@code code == 202}：HTTP 202（受理语义；diagnose/cancel 本就在 body 中返回 202，
 *       execute 依靠这条规则翻成 HTTP 202）；</li>
 *   <li>其余（200 成功）：不处理，保持容器原样。</li>
 * </ul>
 *
 * <p>只在 {@code /ops/} 前缀上生效：{@code /internal/**}（服务间调用，客户端按信封解码）与后台其它接口
 * 维持既有信封，避免影响服务间调用的响应解析。成功响应的 body 完全不变（前端仍可读 code/message/data）。
 */
@ControllerAdvice(basePackages = "com.dev.mall.admin")
public class OpsHttpStatusAdvice implements ResponseBodyAdvice<Object> {

    static final String OPS_PREFIX = "/ops/";

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    /** 非 CommonResult 响应、非 /ops/ 路径一律原样返回；命中时按 body 的 code 设置 HTTP 状态码。 */
    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
                                  Class<? extends HttpMessageConverter<?>> selectedConverterType,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        if (!(body instanceof CommonResult<?> result)) {
            return body;
        }
        String path = request.getURI().getPath();
        if (path == null || !(path.startsWith(OPS_PREFIX) || path.equals("/ops"))) {
            return body;
        }
        long code = result.getCode();
        if (code == 202) {
            response.setStatusCode(HttpStatus.ACCEPTED);
        } else if (code >= 400 && code <= 599) {
            response.setStatusCode(org.springframework.http.HttpStatusCode.valueOf((int) code));
        }
        return body;
    }
}
