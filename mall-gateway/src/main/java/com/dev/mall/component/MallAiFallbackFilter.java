package com.dev.mall.component;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

/**
 * mall-ai 路由的降级信封：连不上、连接超时、读超时一律回统一的 JSON 503，不把 502/HTML 错误页透给前端。
 *
 * <p>为什么放在网关而不是让前端认多种失败：mall-ai 挂掉时 Netty 抛的是 {@code ConnectException}，
 * 响应超时抛 {@code ResponseStatusException(504)}，两者形状不同；如果原样冒出去，前端要分别处理
 * "连接失败"和"超时"两种分支，而且 Spring 默认错误页是 HTML。这里统一成与业务信封同形的
 * {@code {code,message,data}}，前端只认一个 {@code code:50301}。
 *
 * <p>只拦 {@code /mall-ai/**}：其它路由的失败语义各不相同（例如 admin 的 401/403 是业务裁决），
 * 不能一起改写。响应已经提交（SSE 已经在推流）时不再写信封——头已经发出去了，硬写只会把连接弄坏。
 *
 * <p>顺序取 {@link Ordered#HIGHEST_PRECEDENCE}：必须在 {@code NettyRoutingFilter} 之前包住整条链，
 * 否则路由过滤器先跑、异常绕过本过滤器。
 */
@Component
public class MallAiFallbackFilter implements GlobalFilter, Ordered {

    private static final Logger LOGGER = LoggerFactory.getLogger(MallAiFallbackFilter.class);
    private static final String AI_PATH_PREFIX = "/mall-ai/";
    /** 与任务栏 A-P2 约定一致：降级体业务码 50301、提示语固定、Retry-After 5 秒。 */
    static final String FALLBACK_BODY =
            "{\"code\":50301,\"message\":\"AI 服务暂不可用，请稍后重试\",\"data\":null}";
    static final String RETRY_AFTER_SECONDS = "5";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        if (!path.startsWith(AI_PATH_PREFIX)) {
            return chain.filter(exchange);
        }
        return chain.filter(exchange).onErrorResume(error -> {
            if (exchange.getResponse().isCommitted()) {
                // SSE 已经推了一半：只能断流，让客户端按 Last-Event-ID 重连，不能再写响应体。
                return Mono.error(error);
            }
            LOGGER.warn("[mall-ai] 网关降级 path={} error={}: {}",
                    path, error.getClass().getSimpleName(), error.getMessage());
            return writeFallback(exchange);
        });
    }

    private Mono<Void> writeFallback(ServerWebExchange exchange) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        response.getHeaders().setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        response.getHeaders().set("Retry-After", RETRY_AFTER_SECONDS);
        DataBuffer buffer = response.bufferFactory()
                .wrap(FALLBACK_BODY.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
