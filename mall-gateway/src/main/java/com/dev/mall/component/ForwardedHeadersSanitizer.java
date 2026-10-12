package com.dev.mall.component;

import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;

/**
 * 批329 · RL3 第二层「甲」启用路径 b 的落地（用户令「按推荐帮我完工」）：**入口侧净化 `X-Forwarded-For`**。
 *
 * <p>背景（D101 四组实测）：SCG 4.3.4 内置的 `XForwardedHeadersFilter` 对**客户端自带的** XFF
 * 既不追加也不清洗（只在客户端没带时才填入对端）⇒ 下游若采信末跳，等于采信攻击者可控值
 * （E1 现场：`peer=192.168.100.1 xff=8.8.8.8 ⇒ 8.8.8.8`）。本过滤器把网关变成**会洗的入口**：
 * 丢弃客户端自带的 `X-Forwarded-For`，改写为**本跳看到的对端地址**（单一值）。
 *
 * <p>由此 `mall-admin` 的 `AdminRequestOriginParser` + `mall.security.trusted-proxies`
 * 才能安全地取末跳 = 真实客户端；而直连（对端不在可信集）的伪造 XFF 仍被忽略 —— 两条判据在批329 活体现证。
 *
 * <p>边界（写死）：
 * <ul>
 *   <li>只动 `X-Forwarded-For`（本次测量与启用所指的那条）。⛔ 不碰 `X-Forwarded-Proto/Host` 与其余头 ——
 *       若将来在门前加真 LB，本过滤器会把 LB 的地址当"真实客户端"；那种拓扑要改成 append 语义（D101 已记）。</li>
 *   <li>order = **1**：紧跟内置 `XForwardedHeadersFilter`（其缺省 order = 0，字节码现读）之后
 *       ⇒ 本次改写是**最终值**（无论内置过滤器将来被配上什么 trusted-proxies）。</li>
 *   <li>对端地址取不到（循环地址缺失，罕见）⇒ **删头**：宁可下游没有，也不留客户端伪造值。</li>
 * </ul>
 */
@Component
public class ForwardedHeadersSanitizer implements WebFilter, Ordered {

    static final String XFF = "X-Forwarded-For";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        String peer = (remote == null || remote.getAddress() == null)
                ? null : remote.getAddress().getHostAddress();
        ServerHttpRequest mutated = exchange.getRequest().mutate()
                .headers(headers -> {
                    if (peer == null) {
                        headers.remove(XFF);
                    } else {
                        headers.set(XFF, peer);
                    }
                })
                .build();
        return chain.filter(exchange.mutate().request(mutated).build());
    }

    @Override
    public int getOrder() {
        return 1;
    }
}
