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
 * 网关入口侧的 XFF 头清洗：净化 {@code X-Forwarded-For}。
 *
 * <p>背景（实测）：Spring Cloud Gateway 4.3.4 内置的 {@code XForwardedHeadersFilter} 对
 * 客户端自带的 XFF 既不追加也不清洗（只在客户端没带时才填入对端地址），下游若采信末跳，
 * 等于采信攻击者可控的值（例如对端 {@code 192.168.100.1} 自带 {@code xff=8.8.8.8}，
 * 下游读到的就是 {@code 8.8.8.8}）。本过滤器把网关变成会洗的入口：丢弃客户端自带的
 * {@code X-Forwarded-For}，改写为本跳看到的对端地址（单一值）。由此 mall-admin 的
 * {@code AdminRequestOriginParser} 配合 {@code mall.security.trusted-proxies} 才能安全地把
 * 末跳当真实客户端；直连（对端不在可信集）时伪造的 XFF 也一并被忽略。
 *
 * <p>边界（刻意写死）：
 * <ul>
 *   <li>只动 {@code X-Forwarded-For}，不碰 {@code X-Forwarded-Proto/Host} 与其余头 ——
 *       若将来在网关前加真实负载均衡器，本过滤器会把 LB 的地址当"真实客户端"，
 *       那种拓扑要改成 append 语义。</li>
 *   <li>order = 1：紧跟内置 {@code XForwardedHeadersFilter}（缺省 order = 0）之后，
 *       保证本次改写是最终值（无论内置过滤器将来被配上什么 trusted-proxies）。</li>
 *   <li>对端地址取不到（循环地址缺失，罕见）时删头：宁可下游没有，也不留客户端伪造值。</li>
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
