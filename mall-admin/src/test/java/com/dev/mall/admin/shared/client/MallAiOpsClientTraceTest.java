package com.dev.mall.admin.shared.client;

import com.dev.mall.admin.shared.client.MallAiOpsClient;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * L1c：admin → mall-ai 的 HTTP 传播。只有当前 span 存在才写 traceparent；
 * 用本机 JDK HttpServer 收真实出站请求，不依赖 mall-ai/Zipkin。
 */
@DisplayName("L1c admin→mall-ai traceparent")
class MallAiOpsClientTraceTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN = "00f067aa0ba902b7";

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> header = new AtomicReference<>();
    private final AtomicReference<String> protocol = new AtomicReference<>();

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ops/workflows", exchange -> {
            protocol.set(exchange.getProtocol());
            header.set(exchange.getRequestHeaders().getFirst("traceparent"));
            byte[] body = "{\"code\":200,\"message\":\"OK\",\"data\":{}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void sendsTraceparentFromCurrentSpan() throws Exception {
        Tracer tracer = mock(Tracer.class);
        Span span = mock(Span.class);
        TraceContext context = mock(TraceContext.class);
        when(tracer.currentSpan()).thenReturn(span);
        when(span.context()).thenReturn(context);
        when(context.traceId()).thenReturn(TRACE);
        when(context.spanId()).thenReturn(SPAN);
        when(context.sampled()).thenReturn(true);

        MallAiOpsClient client = new MallAiOpsClient(baseUrl, "token");
        ReflectionTestUtils.setField(client, "tracer", tracer);

        client.list("ops.admin");

        assertThat(header.get()).isEqualTo("00-" + TRACE + "-" + SPAN + "-01");
    }

    @Test
    void noSpanMeansNoTraceparent() throws Exception {
        MallAiOpsClient client = new MallAiOpsClient(baseUrl, "token");

        client.list("ops.admin");

        assertThat(header.get()).isNull();
        assertThat(client.traceparent()).isNull();
    }

    @Test
    @DisplayName("真栈现证：admin→mall-ai 固定 HTTP/1.1（uvicorn 不接 h2c Upgrade）")
    void usesHttp11() throws Exception {
        MallAiOpsClient client = new MallAiOpsClient(baseUrl, "token");

        client.list("ops.admin");

        assertThat(protocol.get()).isEqualTo("HTTP/1.1");
    }
}
