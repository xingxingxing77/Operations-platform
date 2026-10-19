package com.dev.mall.component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * mall-admin → **mall-ai** 工作流口的转发客户端（MO-M12wf-9 · 拍板件②）。
 *
 * <p>为什么用 JDK HttpClient 而不是 Feign：建 run 的 **202 + Location 头**必须原样转发给前端
 * （契约：受理 202 带 Location 指向轮询口）⇒ 需要拿到状态码与响应头，Feign 的解码模型拿不到。
 * 鉴权 = `X-Mall-Internal-Token`（服务轨）；actor 以 `X-Mall-Actor` 头随行 ——
 * 🔴 mall-ai 侧只在令牌有效时采信该头（伪造自报无效，见 routes_ops._resolve_workflow_session）。
 */
@Component
public class MallAiOpsClient {

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();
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
        /** 大小写不敏感取头（JDK 客户端/服务端对 Location 的大小写处理有过实测差异，⛔ 别赌）。 */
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

    private AiResponse send(String method, String path, String actor, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(20))
                .header("X-Mall-Internal-Token", internalToken)
                .header("X-Mall-Actor", actor == null ? "svc:admin-proxy" : actor);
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
}
