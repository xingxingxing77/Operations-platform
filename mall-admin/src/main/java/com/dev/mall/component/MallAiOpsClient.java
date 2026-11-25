package com.dev.mall.component;

import com.dev.mall.common.trace.W3cTraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * mall-admin → <b>mall-ai</b> 工作流接口的转发客户端。
 *
 * <p>为什么用 JDK HttpClient 而不是 Feign：创建工作流的 <b>202 + Location 响应头</b>必须原样转发给前端
 * （契约：受理返回 202，Location 指向轮询接口），需要拿到原始状态码与响应头，Feign 的解码模型拿不到。
 * 鉴权用 {@code X-Mall-Internal-Token}（服务间内部令牌）；操作者以 {@code X-Mall-Actor} 头随行——
 * mall-ai 侧只在令牌有效时才采信该头，伪造自报无效（见 mall-ai 的 routes_ops._resolve_workflow_session）。
 */
@Component
public class MallAiOpsClient {

    private final HttpClient http = HttpClient.newBuilder()
            // 🔴 真栈现证（2026-11-25）：uvicorn 只收 HTTP/1.1，JDK 默认 HTTP/2 会先发 h2c Upgrade
            // ⇒ uvicorn 回 “Unsupported upgrade request / Invalid HTTP request”（400 空体）。
            // 固定 1.1 后 P1-2 人工建计划代理才能走通；⛔ 别改回默认。
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();
    /** tracing 未启用时 Bean 可能是 NOOP；只在真有上下文时写 header（⛔ 编 ID）。 */
    @Autowired(required = false)
    private Tracer tracer;
    private final String baseUrl;
    private final String internalToken;
    private final ObjectMapper mapper = new ObjectMapper();

    public MallAiOpsClient(@Value("${mall.ai.base-url:http://127.0.0.1:8000}") String baseUrl,
                           @Value("${mall.internal.token}") String internalToken) {
        this.baseUrl = baseUrl.replaceAll("/$", "");
        this.internalToken = internalToken;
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
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        if (body != null) {
            payload.putAll(body);
        }
        payload.put("incident_no", incidentNo);
        return send("POST", "/ops/repair-plans/draft", actor,
                mapper.writeValueAsString(payload),
                Map.of("Idempotency-Key", idempotencyKey == null ? "" : idempotencyKey));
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
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(20))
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
        Map<String, String> headers = new java.util.LinkedHashMap<>();
        resp.headers().map().forEach((k, v) -> headers.put(k, v.get(0)));
        JsonNode body2;
        try {
            body2 = mapper.readTree(resp.body() == null ? new byte[0] : resp.body());
        } catch (Exception e) {
            body2 = mapper.nullNode();
        }
        return new AiResponse(resp.statusCode(), headers, body2);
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
}
