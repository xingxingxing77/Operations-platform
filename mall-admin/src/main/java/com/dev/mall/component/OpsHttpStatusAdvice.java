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
 * MO-D104-{@code WO-4}：把 {@code /ops/**} 的「信封 HTTP 200 + body code」改成**真 HTTP 状态码**。
 *
 * <p>为什么落在响应建议而不是逐口改分支：ops 面有 **69 个失败分支**（五枚控制器），逐口改签名会把
 * 「body code 是契约」这件事改散；这里只做一件事 —— <b>body 里的 {@code CommonResult.code} 就是线上
 * 状态码</b>，映射面单一、可被一条 IT 全量覆盖。
 *
 * <p>映射规则（只对 {@code /ops/**} 生效；其它面的信封不动）：
 * <ul>
 *   <li>{@code code >= 400} ⇒ 同值 HTTP 状态（400/404/409/423/500/503…，用 {@link HttpStatus#valueOf}
 *       的宽形态 {@code HttpStatus.valueOf(int)} 之外的 {@code HttpStatusCode.valueOf} 以容纳非枚举码）；</li>
 *   <li>{@code code == 202} ⇒ HTTP 202（受理语义；diagnose/cancel 已自带 202，execute 靠这条翻面）；</li>
 *   <li>其余（200 成功）⇒ 不动（保留容器/ResponsEntity 原状）。</li>
 * </ul>
 *
 * <p>⚠️ 只在 {@code /ops/} 前缀上生效：{@code /internal/**}（服务间契约）与后台其它面维持既有信封，
 * 避免把「服务间调用 + Feign 解码」一起翻掉。成功的 body 形状一字不变（前端仍可读 code/message/data）。
 */
@ControllerAdvice(basePackages = "com.dev.mall.controller")
public class OpsHttpStatusAdvice implements ResponseBodyAdvice<Object> {

    static final String OPS_PREFIX = "/ops/";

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
