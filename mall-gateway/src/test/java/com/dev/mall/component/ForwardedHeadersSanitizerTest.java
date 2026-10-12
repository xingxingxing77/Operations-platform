package com.dev.mall.component;

import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批329 · RL3 甲启用路径 b 的判据：入口净化器的四条钉子（全离线，MockServerWebExchange）。
 *
 * <p>钉的失效模式：① 伪造头没被洗掉（= 什么都没做，D101 的洞原样在）；② 没头时不补真值
 * （下游取末跳会拿不到东西）；③ 取不到对端时把伪造值留下（最差形状）；④ 排序不在内置过滤器之后
 * （改写被覆盖 = 静默失效）。
 */
class ForwardedHeadersSanitizerTest {

    private static final String URL = "http://gw/mall-admin/admin/login";

    /** 跑过滤器并回链上那个 exchange（净化后的请求头就在里面）。 */
    private static ServerWebExchange run(MockServerWebExchange exchange) {
        AtomicReference<ServerWebExchange> seen = new AtomicReference<>();
        WebFilterChain chain = ex -> {
            seen.set(ex);
            return Mono.empty();
        };
        new ForwardedHeadersSanitizer().filter(exchange, chain).block();
        return seen.get();
    }

    private static MockServerWebExchange exchangeWith(String peer, String... xffLines) {
        if (peer == null) {
            MockServerHttpRequest r = xffLines.length == 0
                    ? MockServerHttpRequest.get(URL).build()
                    : MockServerHttpRequest.get(URL).header(ForwardedHeadersSanitizer.XFF, xffLines).build();
            return MockServerWebExchange.from(r);
        }
        InetSocketAddress addr = new InetSocketAddress(peer, 45678);
        MockServerHttpRequest r = xffLines.length == 0
                ? MockServerHttpRequest.get(URL).remoteAddress(addr).build()
                : MockServerHttpRequest.get(URL).remoteAddress(addr)
                        .header(ForwardedHeadersSanitizer.XFF, xffLines).build();
        return MockServerWebExchange.from(r);
    }

    @Test
    void forgedXffIsReplacedByTheRealPeer() {
        ServerWebExchange seen = run(exchangeWith("127.0.0.2", "8.8.8.8", "1.1.1.1, 2.2.2.2"));
        // set 语义：多行伪造全被替换成**单一**真值 —— 下游取末跳 = 真值
        assertThat(seen.getRequest().getHeaders().get(ForwardedHeadersSanitizer.XFF))
                .containsExactly("127.0.0.2");
    }

    @Test
    void missingXffIsFilledWithTheRealPeer() {
        ServerWebExchange seen = run(exchangeWith("127.0.0.3"));
        assertThat(seen.getRequest().getHeaders().get(ForwardedHeadersSanitizer.XFF))
                .containsExactly("127.0.0.3");
    }

    @Test
    void withoutRemoteAddressTheForgedHeaderIsRemoved() {
        ServerWebExchange seen = run(exchangeWith(null, "8.8.8.8"));
        assertThat(seen.getRequest().getHeaders().containsKey(ForwardedHeadersSanitizer.XFF))
                .as("取不到对端 ⇒ 宁可没有，也不留伪造值").isFalse();
    }

    @Test
    void otherHeadersAreUntouched() {
        MockServerHttpRequest request = MockServerHttpRequest.get(URL)
                .remoteAddress(new InetSocketAddress("127.0.0.2", 1))
                .header(ForwardedHeadersSanitizer.XFF, "8.8.8.8")
                .header("X-Forwarded-Proto", "https")
                .header("X-Custom", "keep-me")
                .build();
        ServerWebExchange seen = run(MockServerWebExchange.from(request));
        assertThat(seen.getRequest().getHeaders().getFirst("X-Forwarded-Proto")).isEqualTo("https");
        assertThat(seen.getRequest().getHeaders().getFirst("X-Custom")).isEqualTo("keep-me");
    }

    @Test
    void orderRunsRightAfterTheBuiltInFilter() {
        // 内置 XForwardedHeadersFilter 缺省 order = 0（字节码现读）；本过滤器必须严格在其后 ⇒ 改写是最终值
        assertThat(new ForwardedHeadersSanitizer().getOrder()).isEqualTo(1);
    }

    @Test
    void multipleHeaderLinesAreCollapsedToOne() {
        // 直连侧的多行头（网关实测见过 getHeaders 多行）也一样被 set 收拢
        ServerWebExchange seen = run(exchangeWith("127.0.0.2", "a", "b"));
        List<String> values = seen.getRequest().getHeaders().get(ForwardedHeadersSanitizer.XFF);
        assertThat(values).hasSize(1).containsExactly("127.0.0.2");
    }
}
