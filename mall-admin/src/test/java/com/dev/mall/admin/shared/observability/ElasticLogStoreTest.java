package com.dev.mall.admin.shared.observability;

import com.dev.mall.admin.shared.observability.LogStore;

import com.dev.mall.admin.shared.observability.ElasticLogStore;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L1e 日志只读适配：ES 查询体、Basic 认证、白名单字段、失败分档。
 * 本机 JDK HttpServer，不连真 ES。
 */
@DisplayName("L1e 日志只读适配")
class ElasticLogStoreTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> mode = new AtomicReference<>("ok");
    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ops-logs-2026.10.25/_search", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if ("slow".equals(mode.get())) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            int status = switch (mode.get()) {
                case "404" -> 404;
                case "401" -> 401;
                case "500" -> 500;
                default -> 200;
            };
            String payload = "{\"hits\":{\"total\":{\"value\":2},\"hits\":["
                    + "{\"_source\":{\"@timestamp\":\"2026-10-25T10:00:00Z\",\"service\":\"portal\","
                    + "\"level\":\"ERROR\",\"order_id\":\"42\",\"trace_id\":\"" + "a".repeat(32) + "\","
                    + "\"object_ref\":\"order:42\",\"body_redacted\":\"token=*** boom\","
                    + "\"message\":\"原始 message 不应回传\",\"extra\":\"drop\"}},"
                    + "{\"_source\":{\"@timestamp\":\"2026-10-25T09:59:00Z\",\"service\":\"admin\","
                    + "\"level\":\"INFO\",\"body_redacted\":\"" + "x".repeat(4100) + "\"}}"
                    + "]}}";
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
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

    private ElasticLogStore store(String index, String user, String password, long timeout) {
        return new ElasticLogStore(baseUrl, index, user, password, timeout, new ObjectMapper());
    }

    private static LogStore.LogQuery query() {
        return new LogStore.LogQuery("42", null, "corr-1", null, null,
                "ERROR", "portal", "2026-10-25T00:00:00Z", "2026-10-26T00:00:00Z", 50);
    }

    @Test
    void sendsFiltersAndReturnsOnlyWhitelistedRedactedFields() {
        LogStore.LogFetch fetch = store("ops-logs-2026.10.25", "ops_log_reader", "pwd", 1000)
                .query(query());

        assertThat(fetch.status()).isEqualTo(LogStore.Status.OK);
        assertThat(fetch.total()).isEqualTo(2);
        assertThat(fetch.items()).hasSize(2);
        assertThat(fetch.items().get(0))
                .containsEntry("timestamp", "2026-10-25T10:00:00Z")
                .containsEntry("order_id", "42")
                .containsEntry("body_redacted", "token=*** boom")
                .doesNotContainKeys("message", "extra");
        assertThat(fetch.items().get(1).get("body_redacted").toString()).endsWith("…");
        assertThat(body.get()).contains("\"order_id\":\"42\"")
                .contains("\"correlation_id\":\"corr-1\"")
                .contains("\"level\":\"ERROR\"")
                .contains("\"service\":\"portal\"")
                .contains("\"size\":50")
                .contains("@timestamp");
        assertThat(authorization.get()).startsWith("Basic ");
    }

    @Test
    void noCredentialsMeansNoAuthorizationHeader() {
        LogStore.LogFetch fetch = store("ops-logs-2026.10.25", "", "", 1000).query(query());
        assertThat(fetch.status()).isEqualTo(LogStore.Status.OK);
        assertThat(authorization.get()).isNull();
    }

    @Test
    void indexNotFoundIsItsOwnStatus() {
        mode.set("404");
        LogStore.LogFetch fetch = store("ops-logs-2026.10.25", "", "", 1000).query(query());
        assertThat(fetch.status()).isEqualTo(LogStore.Status.NOT_FOUND);
        assertThat(fetch.errorCode()).isEqualTo("LOG_INDEX_NOT_FOUND");
        assertThat(fetch.items()).isEmpty();
    }

    @Test
    void forbiddenAndHttpErrorsAreUnavailable() {
        mode.set("401");
        assertThat(store("ops-logs-2026.10.25", "", "", 1000).query(query()).errorCode())
                .isEqualTo("LOG_STORE_FORBIDDEN");
        mode.set("500");
        LogStore.LogFetch failed = store("ops-logs-2026.10.25", "", "", 1000).query(query());
        assertThat(failed.status()).isEqualTo(LogStore.Status.UNAVAILABLE);
        assertThat(failed.errorCode()).isEqualTo("LOG_STORE_HTTP_500");
    }

    @Test
    void timeoutAndNotConfiguredAreDistinct() {
        mode.set("slow");
        LogStore.LogFetch timeout = store("ops-logs-2026.10.25", "", "", 150).query(query());
        assertThat(timeout.status()).isEqualTo(LogStore.Status.UNAVAILABLE);
        assertThat(timeout.errorCode()).isEqualTo("LOG_STORE_TIMEOUT");

        LogStore.LogFetch notConfigured = new ElasticLogStore("", "ops-logs-*", "", "", 1000,
                new ObjectMapper()).query(query());
        assertThat(notConfigured.status()).isEqualTo(LogStore.Status.NOT_CONFIGURED);
        assertThat(notConfigured.errorCode()).isEqualTo("LOG_STORE_NOT_CONFIGURED");
    }

    @Test
    void incompleteCredentialsAndInvalidIndexDoNotSendRequests() {
        body.set(null);
        LogStore.LogFetch credentials = store("ops-logs-2026.10.25", "user", "", 1000).query(query());
        assertThat(credentials.status()).isEqualTo(LogStore.Status.NOT_CONFIGURED);
        assertThat(credentials.errorCode()).isEqualTo("LOG_STORE_CREDENTIALS_INCOMPLETE");
        assertThat(body.get()).isNull();

        LogStore.LogFetch index = store("Bad Index", "", "", 1000).query(query());
        assertThat(index.status()).isEqualTo(LogStore.Status.NOT_CONFIGURED);
        assertThat(index.errorCode()).isEqualTo("LOG_INDEX_INVALID");
    }
}
