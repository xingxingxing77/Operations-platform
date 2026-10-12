package com.dev.mall.config;

import com.alibaba.csp.sentinel.adapter.spring.webmvc_v6x.callback.RequestOriginParser;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.stereotype.Component;

/**
 * 批317 · RL3 第一层：把 Sentinel 的「来源」明确定义成**对端地址**（TCP 层 `getRemoteAddr()`），
 * 让流控规则的 `limitApp` 来源轴真正可用。
 *
 * <p>为什么必须有这个 Bean（字节码现证，⛔ 不是照抄文档）：SCA 的 `SentinelWebAutoConfiguration`
 * 从容器注入 `Optional&lt;RequestOriginParser&gt;`，**缺省没有任何实现** ⇒
 * `AbstractSentinelInterceptor.parseOrigin` 恒回空串 ⇒ 来源轴失效、所有流量落同一个桶
 * （来源轴的两种规则：`limitApp=指定来源` 与 `limitApp=other` 都读 `Context.getOriginNode()`）。
 *
 * <p>🔴 ⛔ **刻意不读 `X-Forwarded-For`**（决策 **D27**）：本仓未定可信代理策略，XFF 由客户端自定，
 * 采信它等于把限流键交给攻击者。本机直连场景下 `getRemoteAddr()` 就是真实来源；
 * 经网关转发时它是**网关地址**（真正的按客户端分桶 = RL3 第二层 + 可信代理策略，归用户拍）。
 */
@Component
public class AdminRequestOriginParser implements RequestOriginParser {

    @Override
    public String parseOrigin(HttpServletRequest request) {
        return request.getRemoteAddr();
    }
}
