package com.dev.mall.admin.shared.client;

import com.dev.mall.admin.shared.client.MallAiOpsClient;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * admin → mall-ai 的轻量熔断：三态（closed / open / half-open）行为、快速失败、半开探活。
 *
 * <p>用本机 {@link HttpServer} 当 mall-ai 桩，请求计数直接证明"熔断期间没有发出请求"；
 * 时钟用可推进的假钟，不 sleep 30 秒。真实网络超时只用 200 ms 一枪，不拖慢门禁。
 */
@DisplayName("A-P2 admin 侧 mall-ai 熔断")
class MallAiOpsClientCircuitBreakerTest {

    private HttpServer server;
    private ExecutorService executor;
    private String baseUrl;
    private final AtomicInteger requests = new AtomicInteger();
    /** 桩的响应码；测试中途可改。 */
    private volatile int stubStatus = 500;
    /** 桩的响应延迟；用来验证读超时真的生效。 */
    private volatile long stubDelayMillis = 0;

    @BeforeEach
    void startStub() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ops/workflows", exchange -> {
            requests.incrementAndGet();
            if (stubDelayMillis > 0) {
                try {
                    Thread.sleep(stubDelayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = ("{\"code\":" + stubStatus + ",\"message\":\"stub\",\"data\":null}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            try {
                exchange.sendResponseHeaders(stubStatus, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } catch (IOException ignored) {
                // 客户端读超时后连接已关，桩写不进去是预期行为
            }
        });
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopStub() {
        server.stop(0);
        executor.shutdownNow();
    }

    @Test
    @DisplayName("连续 3 次 5xx 后熔断：第 4 次立即回 503 + code:50301，且不再发请求")
    void threeFailuresOpenCircuitAndFourthIsRejectedWithoutRequest() throws Exception {
        MallAiOpsClient client = client(true);

        for (int i = 0; i < 3; i++) {
            assertThat(client.list("t").status()).as("前 3 次照常把 500 透传").isEqualTo(500);
        }
        assertThat(requests.get()).isEqualTo(3);

        long startNanos = System.nanoTime();
        MallAiOpsClient.AiResponse degraded = client.list("t");
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000;

        assertThat(degraded.status()).isEqualTo(503);
        assertThat(degraded.body().get("code").asInt()).isEqualTo(50301);
        assertThat(degraded.body().get("data").isNull()).isTrue();
        assertThat(degraded.headers()).containsEntry("Retry-After", "5");
        assertThat(elapsedMillis).as("熔断期间不走网络，必须立刻返回").isLessThan(500);
        assertThat(requests.get()).as("第 4 次请求根本没有发到桩上").isEqualTo(3);
    }

    @Test
    @DisplayName("熔断到期后放一个探活请求；成功则关闭，后续请求恢复正常")
    void halfOpenProbeSuccessClosesCircuit() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-07T00:00:00Z"));
        MallAiOpsClient client = client(true);
        client.clock = clock;

        failThreeTimes(client);
        clock.advance(Duration.ofSeconds(30));
        stubStatus = 200;

        assertThat(client.list("t").status()).as("探活请求真的发出去且成功").isEqualTo(200);
        assertThat(requests.get()).isEqualTo(4);
        assertThat(client.list("t").status()).as("熔断已关闭，后续照常").isEqualTo(200);
        assertThat(requests.get()).isEqualTo(5);
    }

    @Test
    @DisplayName("熔断到期后探活失败：重新打开，下一次又被快速拒绝")
    void halfOpenProbeFailureReopens() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-07T00:00:00Z"));
        MallAiOpsClient client = client(true);
        client.clock = clock;

        failThreeTimes(client);
        clock.advance(Duration.ofSeconds(30));

        assertThat(client.list("t").status()).as("探活请求被放行，拿到 500").isEqualTo(500);
        assertThat(requests.get()).isEqualTo(4);

        MallAiOpsClient.AiResponse rejected = client.list("t");
        assertThat(rejected.status()).isEqualTo(503);
        assertThat(rejected.body().get("code").asInt()).isEqualTo(50301);
        assertThat(requests.get()).as("重新打开后不再发请求").isEqualTo(4);
    }

    @Test
    @DisplayName("连接失败（连不上）也计入熔断：3 次后第 4 次不再抛异常，直接回降级体")
    void connectFailuresAlsoOpenCircuit() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        MallAiOpsClient client = new MallAiOpsClient(
                "http://127.0.0.1:" + closedPort, "token", 300, 300, true, 3, 30_000);

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> client.list("t")).isInstanceOf(IOException.class);
        }

        MallAiOpsClient.AiResponse degraded = client.list("t");
        assertThat(degraded.status()).isEqualTo(503);
        assertThat(degraded.body().get("code").asInt()).isEqualTo(50301);
    }

    @Test
    @DisplayName("读超时可配：200 ms 到点就抛 HttpTimeoutException，不等默认 10 秒")
    void readTimeoutIsConfigurable() throws Exception {
        stubDelayMillis = 800;
        MallAiOpsClient client = new MallAiOpsClient(
                baseUrl, "token", 1_000, 200, true, 3, 30_000);

        long startNanos = System.nanoTime();
        assertThatThrownBy(() -> client.list("t")).isInstanceOf(HttpTimeoutException.class);
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000;

        assertThat(requests.get()).isEqualTo(1);
        assertThat(elapsedMillis).as("按 200 ms 超时收口，而不是 800 ms 的桩延迟").isLessThan(700);
    }

    @Test
    @DisplayName("开关关闭时不熔断：4 次 500 都照常透传，请求都发出去")
    void disabledBreakerKeepsCalling() throws Exception {
        MallAiOpsClient client = client(false);

        for (int i = 0; i < 4; i++) {
            assertThat(client.list("t").status()).isEqualTo(500);
        }
        assertThat(requests.get()).isEqualTo(4);
    }

    @Test
    @DisplayName("4xx 是业务裁决，不计入熔断：连续 404 后仍然正常请求")
    void clientErrorsDoNotTripCircuit() throws Exception {
        MallAiOpsClient client = client(true);
        stubStatus = 404;

        for (int i = 0; i < 4; i++) {
            assertThat(client.list("t").status()).isEqualTo(404);
        }
        assertThat(requests.get()).isEqualTo(4);

        stubStatus = 200;
        assertThat(client.list("t").status()).isEqualTo(200);
        assertThat(requests.get()).isEqualTo(5);
    }

    @Test
    @DisplayName("真实时钟：30 秒窗口按配置生效——300 ms 到期后自动放行探活，不需要重启")
    void realClockReopensHalfOpenAfterConfiguredWindow() throws Exception {
        // 这里刻意不注入假钟：用系统时钟 + 300 ms 的短窗口，证明"到期自动放行"不是只有假钟能触发。
        MallAiOpsClient client = new MallAiOpsClient(
                baseUrl, "token", 1_000, 1_000, true, 3, 300);

        failThreeTimes(client);
        assertThat(client.list("t").status()).as("窗口内仍然快速拒绝").isEqualTo(503);
        assertThat(requests.get()).isEqualTo(3);

        stubStatus = 200;
        Thread.sleep(350);
        assertThat(client.list("t").status()).as("窗口到期后探活成功").isEqualTo(200);
        assertThat(requests.get()).isEqualTo(4);
    }

    private MallAiOpsClient client(boolean breakerEnabled) {
        MallAiOpsClient client = new MallAiOpsClient(
                baseUrl, "token", 1_000, 1_000, breakerEnabled, 3, 30_000);
        client.clock = new MutableClock(Instant.parse("2026-12-07T00:00:00Z"));
        return client;
    }

    private void failThreeTimes(MallAiOpsClient client) throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(client.list("t").status()).isEqualTo(500);
        }
        assertThat(requests.get()).isEqualTo(3);
    }

    /** 可推进的假钟：测试用 advance 跳过 30 秒熔断窗口。 */
    private static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
