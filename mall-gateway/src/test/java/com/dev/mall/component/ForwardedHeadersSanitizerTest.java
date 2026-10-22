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
 * 网关入口 {@code X-Forwarded-For} 净化器（{@link ForwardedHeadersSanitizer}）的单元测试，
 * 全部离线跑在 MockServerWebExchange 上。
 *
 * <p>每个用例对应一种实现可能失效的方式：① 伪造头没被替换掉（等于什么都没做）；
 * ② 没有该头时不补真实对端地址（下游取最后一跳会拿不到值）；③ 取不到对端地址时反而保留
 * 伪造值（最危险的形态）；④ 过滤器顺序不在内置 {@code XForwardedHeadersFilter} 之后
 * （改写被覆盖 ⇒ 静默失效）。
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
        // 内置 XForwardedHeadersFilter 的缺省 order 为 0；本过滤器必须严格排在其后，改写才是最终生效值
        assertThat(new ForwardedHeadersSanitizer().getOrder()).isEqualTo(1);
    }

    @Test
    void multipleHeaderLinesAreCollapsedToOne() {
        // 直连场景也会出现多行头（getHeaders 返回多行），同样被 set 收拢成单一值
        ServerWebExchange seen = run(exchangeWith("127.0.0.2", "a", "b"));
        List<String> values = seen.getRequest().getHeaders().get(ForwardedHeadersSanitizer.XFF);
        assertThat(values).hasSize(1).containsExactly("127.0.0.2");
    }
}
