package com.dev.mall.admin.shared.observability;

import com.dev.mall.admin.shared.observability.ZipkinTraceStore;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L1c · Zipkin 只读适配：成功归一、敏感 tag 脱敏、截断、以及五档失败。
 *
 * <p>用 JDK 自带的 HttpServer 起一个本机 stub，⛔ 依赖真实 Zipkin 或网络。
 */
@DisplayName("L1c Zipkin 只读适配")
class ZipkinTraceStoreTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v2/trace/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String id = path.substring(path.lastIndexOf('/') + 1);
            if (id.startsWith("404")) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            if (id.startsWith("bad")) {
                byte[] body = "{\"code\":500}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
                return;
            }
            if (id.startsWith("dead")) {
                try {
                    Thread.sleep(600);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            String body = "["
                    + "{\"traceId\":\"" + TRACE_ID + "\",\"id\":\"00f067aa0ba902b7\","
                    + "\"name\":\"GET /api/orders\",\"kind\":\"SERVER\","
                    + "\"timestamp\":1700000000000000,\"duration\":1000,"
                    + "\"localEndpoint\":{\"serviceName\":\"gateway\"},"
                    + "\"tags\":{\"http.url\":\"http://gw/orders?token=secret\","
                    + "\"authorization\":\"Bearer x\",\"safe\":\"ok\"}},"
                    + "{\"traceId\":\"" + TRACE_ID + "\",\"id\":\"00f067aa0ba902b8\","
                    + "\"parentId\":\"00f067aa0ba902b7\",\"name\":\"SELECT order\","
                    + "\"timestamp\":1700000000000500,\"duration\":2000,"
                    + "\"localEndpoint\":{\"serviceName\":\"order-service\"},"
                    + "\"tags\":{\"db.statement\":\"SELECT ?\"}}"
                    + "]";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private ZipkinTraceStore store(int maxSpans, long timeoutMs) {
        return new ZipkinTraceStore(baseUrl, timeoutMs, maxSpans, new ObjectMapper());
    }

    @Test
    void okTraceIsNormalizedAndSensitiveTagsAreRedacted() {
        TraceStore.TraceFetch fetch = store(10, 1000).fetch(TRACE_ID);

        assertThat(fetch.status()).isEqualTo(TraceStore.Status.OK);
        assertThat(fetch.errorCode()).isNull();
        assertThat(fetch.spans()).hasSize(2);
        TraceStore.SpanView first = fetch.spans().get(0);
        assertThat(first.service()).isEqualTo("gateway");
        assertThat(first.operation()).isEqualTo("GET /api/orders");
        assertThat(first.start_at()).isEqualTo("2023-11-14T22:13:20Z");
        assertThat(first.duration_us()).isEqualTo(1000);
        assertThat(first.tags()).containsEntry("safe", "ok");
        assertThat(first.tags()).doesNotContainKey("authorization");
        assertThat(first.tags().get("http.url")).isEqualTo("http://gw/orders");
    }

    @Test
    void tooManySpansIsTruncatedNotSilentlyDropped() {
        TraceStore.TraceFetch fetch = store(1, 1000).fetch(TRACE_ID);

        assertThat(fetch.status()).isEqualTo(TraceStore.Status.OK);
        assertThat(fetch.spans()).hasSize(1);
        assertThat(fetch.truncated()).isTrue();
    }

    @Test
    void notFoundIsItsOwnStatus() {
        TraceStore.TraceFetch fetch = store(10, 1000).fetch("40400000000000000000000000000000");

        assertThat(fetch.status()).isEqualTo(TraceStore.Status.NOT_FOUND);
        assertThat(fetch.errorCode()).isEqualTo("ZIPKIN_TRACE_NOT_FOUND");
        assertThat(fetch.spans()).isEmpty();
    }

    @Test
    void httpErrorIsUnavailableNotAnEmptyTrace() {
        TraceStore.TraceFetch fetch = store(10, 1000).fetch("bad00000000000000000000000000000");

        assertThat(fetch.status()).isEqualTo(TraceStore.Status.UNAVAILABLE);
        assertThat(fetch.errorCode()).isEqualTo("ZIPKIN_HTTP_500");
    }

    @Test
    void timeoutIsUnavailable() {
        TraceStore.TraceFetch fetch = store(10, 150).fetch("dead0000000000000000000000000000");

        assertThat(fetch.status()).isEqualTo(TraceStore.Status.UNAVAILABLE);
        assertThat(fetch.errorCode()).isEqualTo("ZIPKIN_TIMEOUT");
    }

    @Test
    void notConfiguredDoesNotGuessAnAddress() {
        TraceStore.TraceFetch fetch = new ZipkinTraceStore("", 1000, 10, new ObjectMapper()).fetch(TRACE_ID);

        assertThat(fetch.status()).isEqualTo(TraceStore.Status.NOT_CONFIGURED);
        assertThat(fetch.errorCode()).isEqualTo("ZIPKIN_NOT_CONFIGURED");
    }

    @Test
    void invalidTraceIdIsRejectedBeforeAnyNetworkCall() {
        TraceStore.TraceFetch fetch = store(10, 1000).fetch("not-a-trace");

        assertThat(fetch.status()).isEqualTo(TraceStore.Status.INVALID);
        assertThat(fetch.errorCode()).isEqualTo("TRACE_ID_INVALID");
    }
}
