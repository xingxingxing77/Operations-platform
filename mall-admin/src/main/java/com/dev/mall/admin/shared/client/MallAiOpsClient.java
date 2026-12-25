package com.dev.mall.admin.shared.client;

import com.dev.mall.common.trace.W3cTraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * mall-admin → <b>mall-ai</b> 工作流接口的转发客户端。
 *
 * <p>为什么用 JDK HttpClient 而不是 Feign：创建工作流的 <b>202 + Location 响应头</b>必须原样转发给前端
 * （契约：受理返回 202，Location 指向轮询接口），需要拿到原始状态码与响应头，Feign 的解码模型拿不到。
 * 鉴权用 {@code X-Mall-Internal-Token}（服务间内部令牌）；操作者以 {@code X-Mall-Actor} 头随行——
 * mall-ai 侧只在令牌有效时才采信该头，伪造自报无效（见 mall-ai 的 routes_ops._resolve_workflow_session）。
 *
 * <p>2026-12-07 批A-P2 加了两件失败保护：读超时从写死的 20 秒改成可配的 10 秒（{@code mall.ai.read-timeout-ms}）；
 * 连续失败达到阈值后在本地熔断（单实例内存，不引 Resilience4j）。熔断打开期间不再发请求，直接回
 * {@code 503 + code:50301} 信封，调用方不用每次都等满 10 秒。
 */
@Component
public class MallAiOpsClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(MallAiOpsClient.class);
    /** 降级体业务码：与任务栏 A-P2 的约定一致，前端按这一个码识别"AI 服务暂不可用"。 */
    private static final int FALLBACK_CODE = 50301;
    private static final String FALLBACK_MESSAGE = "AI 服务暂不可用，请稍后重试";
    private static final String RETRY_AFTER_SECONDS = "5";

    private final HttpClient http;
    /** tracing 未启用时 Bean 可能是 NOOP；只在真有上下文时写 header（⛔ 编 ID）。 */
    @Autowired(required = false)
    private Tracer tracer;
    private final String baseUrl;
    private final String internalToken;
    private final ObjectMapper mapper = new ObjectMapper();
    private final long readTimeoutMillis;

    // ---- 轻量熔断：单实例内存 ----
    // 为什么不上 Resilience4j：当前只有一个 admin 实例，三个字段足够；多实例时再换 Redis，不提前引依赖。
    private final boolean circuitBreakerEnabled;
    private final int failureThreshold;
    private final long openMillis;
    private final Object breakerLock = new Object();
    /** 连续失败次数；成功一次清零。 */
    private int consecutiveFailures;
    /** 熔断截止时刻（epoch millis）；0 = 关闭（closed）。 */
    private long openUntilMillis;
    /** 半开（half-open）时是否已有一个探活请求在路上，避免同时放多个。 */
    private boolean probeInFlight;

    /** 测试注入用：默认系统时钟，单测换成可推进的假钟，不 sleep 30 秒。 */
    Clock clock = Clock.systemUTC();

    /** 测试与旧调用方用的默认配置：3 秒连接、10 秒读、熔断开（3 次失败 / 30 秒）。 */
    public MallAiOpsClient(String baseUrl, String internalToken) {
        this(baseUrl, internalToken, 3000, 10000, true, 3, 30000);
    }

    @Autowired
    public MallAiOpsClient(@Value("${mall.ai.base-url:http://127.0.0.1:8000}") String baseUrl,
                           @Value("${mall.internal.token}") String internalToken,
                           @Value("${mall.ai.connect-timeout-ms:3000}") long connectTimeoutMillis,
                           @Value("${mall.ai.read-timeout-ms:10000}") long readTimeoutMillis,
                           @Value("${mall.ai.circuit-breaker.enabled:true}") boolean circuitBreakerEnabled,
                           @Value("${mall.ai.circuit-breaker.failure-threshold:3}") int failureThreshold,
                           @Value("${mall.ai.circuit-breaker.open-ms:30000}") long openMillis) {
        this.baseUrl = baseUrl.replaceAll("/$", "");
        this.internalToken = internalToken;
        this.readTimeoutMillis = readTimeoutMillis;
        this.circuitBreakerEnabled = circuitBreakerEnabled;
        this.failureThreshold = failureThreshold;
        this.openMillis = openMillis;
        this.http = HttpClient.newBuilder()
                // 🔴 真栈现证（2026-11-25）：uvicorn 只收 HTTP/1.1，JDK 默认 HTTP/2 会先发 h2c Upgrade
                // ⇒ uvicorn 回 “Unsupported upgrade request / Invalid HTTP request”（400 空体）。
                // 固定 1.1 后 P1-2 人工建计划代理才能走通；⛔ 别改回默认。
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(connectTimeoutMillis)).build();
    }

    /** 转发结果：状态码 + 头 + 已解析的 JSON 体（mall-ai 的信封即 CommonResult 形状，原样透传）。 */
    public record AiResponse(int status, Map<String, String> headers, JsonNode body) {
        /** 大小写不敏感取头（JDK 客户端/服务端对 Location 的大小写处理存在差异，不能假设固定大小写）。 */
        public String location() {
            return headers.entrySet().stream()
                    .filter(e -> "Location".equalsIgnoreCase(e.getKey()))
                    .map(Map.Entry::getValue).findFirst().orElse(null);
        }
    }

    public AiResponse create(String actor, Map<String, Object> body) throws Exception {
        return send("POST", "/ops/workflows", actor,
                mapper.writeValueAsString(body == null ? Map.of() : body));
    }

    public AiResponse list(String actor) throws Exception {
        return send("GET", "/ops/workflows", actor, null);
    }

    public AiResponse detail(String actor, long runId) throws Exception {
        return send("GET", "/ops/workflows/" + runId, actor, null);
    }

    public AiResponse tick(String actor, long runId, Map<String, Object> body) throws Exception {
        return send("POST", "/ops/workflows/" + runId + "/tick", actor,
                mapper.writeValueAsString(body == null ? Map.of() : body));
    }

    /** P1-4 人工跳过非可执行步骤（admin 代理；actor 必须是 admin:<loginId>）。 */
    public AiResponse skipStep(String actor, long runId, int stepNo, String idempotencyKey,
                               Map<String, Object> body) throws Exception {
        return send("POST", "/ops/workflows/" + runId + "/steps/" + stepNo + "/skip", actor,
                mapper.writeValueAsString(body == null ? Map.of() : body),
                Map.of("Idempotency-Key", idempotencyKey == null ? "" : idempotencyKey));
    }

    /** P1-1 人工建计划：admin 代理到 mall-ai 起草服务；incident_no 由路径强制覆盖。 */
    public AiResponse draftPlan(String actor, String incidentNo, String idempotencyKey,
                                Map<String, Object> body) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (body != null) {
            payload.putAll(body);
        }
        payload.put("incident_no", incidentNo);
        return send("POST", "/ops/repair-plans/draft", actor,
                mapper.writeValueAsString(payload),
                Map.of("Idempotency-Key", idempotencyKey == null ? "" : idempotencyKey));
    }

    /** X-P2 只读运维助手：Agent/模型选项回读（配置驱动，不返假模型）。 */
    public AiResponse assistantOptions(String actor) throws Exception {
        return send("GET", "/ops/assistant/options", actor, null);
    }

    /** X-P2 只读运维助手问答：只读上下文已由 admin 服务端校验裁剪后转发。 */
    public AiResponse assistantChat(String actor, Map<String, Object> body) throws Exception {
        return send("POST", "/ops/assistant/chat", actor,
                mapper.writeValueAsString(body == null ? Map.of() : body));
    }

    /** 规则质量账本只读查询（复用 mall-ai 的 ops_quality 聚合口径，按 detected_at 时间窗）。 */
    public AiResponse qualityLedger(String actor, int days) throws Exception {
        return send("GET", "/ops/quality/ledger?days=" + days, actor, null);
    }

    /** L6-3 知识库检索代理（浏览器不直连 AI/ES）。`queryString` 已由调用方做过 URL 编码。 */
    public AiResponse runbookSearch(String actor, String queryString) throws Exception {
        return send("GET", "/ops/internal/runbook/search"
                + (queryString == null || queryString.isBlank() ? "" : "?" + queryString), actor, null);
    }

    /** L6-3 知识库详情代理；`encodedChunkId` 必须是 URL 编码后的值。 */
    public AiResponse runbookChunk(String actor, String encodedChunkId, String queryString) throws Exception {
        return send("GET", "/ops/internal/runbook/chunks/" + encodedChunkId
                + (queryString == null || queryString.isBlank() ? "" : "?" + queryString), actor, null);
    }

    /** 统一发送：返回原始状态码、响应头与解析后的 JSON 体；体不是合法 JSON 时置为 null 节点。 */
    private AiResponse send(String method, String path, String actor, String json) throws Exception {
        return send(method, path, actor, json, Map.of());
    }

    private AiResponse send(String method, String path, String actor, String json,
                            Map<String, String> extraHeaders) throws Exception {
        Permit permit = acquirePermit();
        if (permit == Permit.REJECT) {
            // 熔断打开：不再发请求，直接给出与网关同形的降级体（前端只认 code:50301）。
            return circuitOpenResponse();
        }
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofMillis(readTimeoutMillis))
                    .header("X-Mall-Internal-Token", internalToken)
                    .header("X-Mall-Actor", actor == null ? "svc:admin-proxy" : actor);
            extraHeaders.forEach(b::header);
            String traceparent = traceparent();
            if (traceparent != null) {
                b.header("traceparent", traceparent);
            }
            if ("POST".equals(method)) {
                b.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json == null ? "{}" : json));
            } else {
                b.GET();
            }
            HttpResponse<byte[]> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            // 5xx 说明上游"活着但干不了活"（例如数据库连不上）：计入熔断；4xx 是业务裁决，不计。
            if (resp.statusCode() >= 500) {
                recordFailure(permit);
            } else {
                recordSuccess(permit);
            }
            Map<String, String> headers = new LinkedHashMap<>();
            resp.headers().map().forEach((k, v) -> headers.put(k, v.get(0)));
            JsonNode body2;
            try {
                body2 = mapper.readTree(resp.body() == null ? new byte[0] : resp.body());
            } catch (Exception e) {
                body2 = mapper.nullNode();
            }
            return new AiResponse(resp.statusCode(), headers, body2);
        } catch (Exception e) {
            recordFailure(permit);
            throw e;
        }
    }

    /** 当前 span 的 W3C 头；无 tracing/无上下文返回 null（包级可见便于单测）。 */
    String traceparent() {
        Span span = tracer == null ? null : tracer.currentSpan();
        if (span == null || span.context() == null) {
            return null;
        }
        return W3cTraceContext.format(span.context().traceId(), span.context().spanId(),
                span.context().sampled());
    }

    // ------------------------------------------------------------------
    // 轻量熔断状态机（closed → open → half-open → closed/open）
    // ------------------------------------------------------------------

    private enum Permit { NORMAL, PROBE, REJECT }

    /**
     * 取许可：关闭（closed）放行；打开（open）拒绝；到期后进入半开（half-open），只放一个探活请求。
     * 三种状态切换都留一行 warn，带连续失败次数，排障时可直接 grep {@code [mall-ai] 熔断}。
     */
    private Permit acquirePermit() {
        if (!circuitBreakerEnabled) {
            return Permit.NORMAL;
        }
        synchronized (breakerLock) {
            if (openUntilMillis == 0) {
                return Permit.NORMAL;
            }
            if (clock.millis() < openUntilMillis) {
                return Permit.REJECT;
            }
            if (probeInFlight) {
                return Permit.REJECT;
            }
            probeInFlight = true;
            LOGGER.warn("[mall-ai] 熔断半开（half-open）：连续失败 {} 次，放一个探活请求",
                    consecutiveFailures);
            return Permit.PROBE;
        }
    }

    private void recordSuccess(Permit permit) {
        if (!circuitBreakerEnabled) {
            return;
        }
        synchronized (breakerLock) {
            if (permit == Permit.PROBE) {
                probeInFlight = false;
            }
            if (openUntilMillis != 0) {
                LOGGER.warn("[mall-ai] 熔断关闭（closed）：探活成功，连续失败清零");
            }
            openUntilMillis = 0;
            consecutiveFailures = 0;
        }
    }

    private void recordFailure(Permit permit) {
        if (!circuitBreakerEnabled) {
            return;
        }
        synchronized (breakerLock) {
            consecutiveFailures++;
            if (permit == Permit.PROBE) {
                probeInFlight = false;
                openUntilMillis = clock.millis() + openMillis;
                LOGGER.warn("[mall-ai] 熔断重新打开（open）：探活失败，连续失败 {} 次，{} 秒内直接降级",
                        consecutiveFailures, openMillis / 1000);
                return;
            }
            if (openUntilMillis == 0 && consecutiveFailures >= failureThreshold) {
                openUntilMillis = clock.millis() + openMillis;
                LOGGER.warn("[mall-ai] 熔断打开（open）：连续失败 {} 次，{} 秒内直接降级",
                        consecutiveFailures, openMillis / 1000);
            }
        }
    }

    /** 熔断期间的降级体：形状与 mall-ai/网关一致，调用方原样透传给前端。 */
    private AiResponse circuitOpenResponse() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Retry-After", RETRY_AFTER_SECONDS);
        JsonNode body = mapper.createObjectNode()
                .put("code", FALLBACK_CODE)
                .put("message", FALLBACK_MESSAGE)
                .putNull("data");
        return new AiResponse(503, headers, body);
    }
}
