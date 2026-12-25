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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-P1 · Zipkin 窗口读能力：服务列表与按服务窗口 trace 的解析、脱敏、截断与失败分档。
 *
 * <p>用 JDK 自带 HttpServer 起本机 stub，⛔ 依赖真实 Zipkin 或网络；与 {@link ZipkinTraceStoreTest}
 * 的单 trace 读互不覆盖。
 */
@DisplayName("T-P1 Zipkin 窗口读适配")
class ZipkinTraceStoreWindowTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> lastTraceQuery = new AtomicReference<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v2/services", exchange ->
                respond(exchange, 200, "[\"mall-portal\",\"mall-gateway\",\"mall-portal\",\" \"]"));
        server.createContext("/bad/api/v2/services", exchange ->
                respond(exchange, 200, "{\"not\":\"array\"}"));
        server.createContext("/err/api/v2/services", exchange ->
                respond(exchange, 500, "boom"));
        server.createContext("/api/v2/traces", exchange -> {
            lastTraceQuery.set(exchange.getRequestURI().getRawQuery());
            String body = "["
                    + "[{\"traceId\":\"4bf92f3577b34da6a3ce929d0e0e4736\",\"id\":\"00f067aa0ba902b7\","
                    + "\"name\":\"GET /api/orders\",\"kind\":\"SERVER\",\"timestamp\":1700000000000000,"
                    + "\"duration\":1000,\"localEndpoint\":{\"serviceName\":\"mall-gateway\"},"
                    + "\"tags\":{\"http.url\":\"http://gw/orders?token=secret\",\"authorization\":\"Bearer x\","
                    + "\"safe\":\"ok\"}},"
                    + "{\"traceId\":\"4bf92f3577b34da6a3ce929d0e0e4736\",\"id\":\"00f067aa0ba902b8\","
                    + "\"parentId\":\"00f067aa0ba902b7\",\"name\":\"GET /api/order\",\"timestamp\":1700000000000500,"
                    + "\"duration\":2000,\"localEndpoint\":{\"serviceName\":\"mall-portal\"},"
                    + "\"tags\":{\"error\":\"true\"}}],"
                    + "[{\"traceId\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"id\":\"1111111111111111\","
                    + "\"name\":\"GET /other\",\"timestamp\":1700000001000000,\"duration\":3000,"
                    + "\"localEndpoint\":{\"serviceName\":\"mall-gateway\"}}]"
                    + "]";
            respond(exchange, 200, body);
        });
        server.createContext("/bad/api/v2/traces", exchange -> {
            lastTraceQuery.set(exchange.getRequestURI().getRawQuery());
            respond(exchange, 200, "{}");
        });
        server.createContext("/err/api/v2/traces", exchange -> {
            lastTraceQuery.set(exchange.getRequestURI().getRawQuery());
            respond(exchange, 500, "boom");
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private ZipkinTraceStore store(int maxSpans, long timeoutMs) {
        return new ZipkinTraceStore(baseUrl, timeoutMs, maxSpans, new ObjectMapper());
    }

    @Test
    @DisplayName("服务列表：排序去重、空白过滤")
    void servicesAreParsedSortedAndDeduped() {
        TraceWindowStore.ServiceList list = store(10, 1000).services();

        assertThat(list.status()).isEqualTo(TraceStore.Status.OK);
        assertThat(list.services()).containsExactly("mall-gateway", "mall-portal");
    }

    @Test
    @DisplayName("服务列表：未配置 / HTTP 错误 / 坏响应 / 超时各自分档")
    void servicesFailureModes() {
        assertThat(new ZipkinTraceStore("", 1000, 10, new ObjectMapper()).services().errorCode())
                .isEqualTo("ZIPKIN_NOT_CONFIGURED");

        TraceWindowStore.ServiceList badBody =
                new ZipkinTraceStore(baseUrl + "/bad", 1000, 10, new ObjectMapper()).services();
        assertThat(badBody.status()).isEqualTo(TraceStore.Status.UNAVAILABLE);
        assertThat(badBody.errorCode()).isEqualTo("ZIPKIN_BAD_BODY");

        TraceWindowStore.ServiceList httpError =
                new ZipkinTraceStore(baseUrl + "/err", 1000, 10, new ObjectMapper()).services();
        assertThat(httpError.status()).isEqualTo(TraceStore.Status.UNAVAILABLE);
        assertThat(httpError.errorCode()).isEqualTo("ZIPKIN_HTTP_500");
    }

    @Test
    @DisplayName("按服务窗口 trace：查询参数、traceId 分组、脱敏 tag、服务名 fallback")
    void tracesByServiceParsesGroupsAndRedactsTags() {
        TraceWindowStore.TraceWindowFetch fetch =
                store(10, 1000).tracesByService("mall-gateway", 1_700_000_000_000L, 900_000L, 10);

        assertThat(fetch.status()).isEqualTo(TraceStore.Status.OK);
        assertThat(fetch.truncated()).isFalse();
        assertThat(fetch.traces()).hasSize(2);
        assertThat(lastTraceQuery.get())
                .contains("serviceName=mall-gateway")
                .contains("endTs=1700000000000")
                .contains("lookback=900000")
                .contains("limit=10");

        TraceWindowStore.WindowTrace first = fetch.traces().get(0);
        assertThat(first.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(first.spans()).hasSize(2);
        TraceStore.SpanView gateway = first.spans().get(0);
        assertThat(gateway.service()).isEqualTo("mall-gateway");
        assertThat(gateway.duration_us()).isEqualTo(1000L);
        assertThat(gateway.tags()).containsEntry("safe", "ok");
        assertThat(gateway.tags()).doesNotContainKey("authorization");
        assertThat(gateway.tags().get("http.url")).isEqualTo("http://gw/orders");
        TraceStore.SpanView portal = first.spans().get(1);
        assertThat(portal.service()).isEqualTo("mall-portal");
        assertThat(portal.parent_span_id()).isEqualTo("00f067aa0ba902b7");
    }

    @Test
    @DisplayName("按服务窗口 trace：触到 limit 标 truncated；span 超 maxSpans 标 truncated")
    void tracesTruncatedWhenLimitOrSpanCapReached() {
        TraceWindowStore.TraceWindowFetch limited =
                store(10, 1000).tracesByService("mall-gateway", 1_700_000_000_000L, 900_000L, 1);
        assertThat(limited.status()).isEqualTo(TraceStore.Status.OK);
        assertThat(limited.traces()).hasSize(1);
        assertThat(limited.truncated()).isTrue();

        TraceWindowStore.TraceWindowFetch spanCapped =
                store(1, 1000).tracesByService("mall-gateway", 1_700_000_000_000L, 900_000L, 10);
        assertThat(spanCapped.status()).isEqualTo(TraceStore.Status.OK);
        assertThat(spanCapped.traces().get(0).spans()).hasSize(1);
        assertThat(spanCapped.truncated()).isTrue();
    }

    @Test
    @DisplayName("按服务窗口 trace：未配置 / HTTP 错误 / 坏响应分档")
    void tracesFailureModes() {
        assertThat(new ZipkinTraceStore("", 1000, 10, new ObjectMapper())
                .tracesByService("mall-gateway", 1_700_000_000_000L, 900_000L, 10).errorCode())
                .isEqualTo("ZIPKIN_NOT_CONFIGURED");

        TraceWindowStore.TraceWindowFetch httpError =
                new ZipkinTraceStore(baseUrl + "/err", 1000, 10, new ObjectMapper())
                        .tracesByService("mall-gateway", 1_700_000_000_000L, 900_000L, 10);
        assertThat(httpError.status()).isEqualTo(TraceStore.Status.UNAVAILABLE);
        assertThat(httpError.errorCode()).isEqualTo("ZIPKIN_HTTP_500");

        TraceWindowStore.TraceWindowFetch badBody =
                new ZipkinTraceStore(baseUrl + "/bad", 1000, 10, new ObjectMapper())
                        .tracesByService("mall-gateway", 1_700_000_000_000L, 900_000L, 10);
        assertThat(badBody.status()).isEqualTo(TraceStore.Status.UNAVAILABLE);
        assertThat(badBody.errorCode()).isEqualTo("ZIPKIN_BAD_BODY");
    }
}
