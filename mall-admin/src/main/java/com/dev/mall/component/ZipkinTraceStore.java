package com.dev.mall.component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Zipkin HTTP 只读适配（L1c）。
 *
 * <p>配置键：{@code mall.ops.trace.store-url}（空 = 未配置，⛔ 编一个默认地址去连）、
 * {@code mall.ops.trace.timeout-ms}、{@code mall.ops.trace.max-spans}。
 * 浏览器不直连 Zipkin：本类只在 admin 进程内被读口调用，出站请求不带任何用户凭据。
 *
 * <p>失败分档：未配置 / ID 非法 / 404 未命中 / 超时或 5xx 不可用；
 * ⛔ 把其中任何一种折成「空 span 列表」。
 */
@Component
public class ZipkinTraceStore implements TraceStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(ZipkinTraceStore.class);
    private static final Pattern TRACE_ID = Pattern.compile("^[0-9a-f]{16}([0-9a-f]{16})?$");
    private static final int MAX_TAGS = 30;
    private static final int MAX_TAG_CHARS = 256;
    private static final List<String> SENSITIVE_KEY_PARTS = List.of(
            "authorization", "token", "password", "secret", "cookie",
            "api-key", "apikey", "signature", "phone", "mobile", "idcard", "email", "pay");

    private final String baseUrl;
    private final boolean configured;
    private final long timeoutMs;
    private final int maxSpans;
    private final ObjectMapper objectMapper;
    private final HttpClient http;

    public ZipkinTraceStore(@Value("${mall.ops.trace.store-url:}") String storeUrl,
                            @Value("${mall.ops.trace.timeout-ms:1500}") long timeoutMs,
                            @Value("${mall.ops.trace.max-spans:500}") int maxSpans,
                            ObjectMapper objectMapper) {
        String normalized = storeUrl == null ? "" : storeUrl.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        boolean valid = false;
        if (!normalized.isEmpty()) {
            try {
                URI uri = URI.create(normalized);
                valid = uri.getScheme() != null && uri.getHost() != null;
            } catch (IllegalArgumentException e) {
                LOGGER.warn("mall.ops.trace.store-url 不是合法 URL，按未配置处理（不猜默认地址）");
            }
        }
        this.baseUrl = valid ? normalized : "";
        this.configured = valid;
        this.timeoutMs = Math.max(100L, Math.min(timeoutMs, 10_000L));
        this.maxSpans = Math.max(1, Math.min(maxSpans, 2_000));
        this.objectMapper = objectMapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(this.timeoutMs))
                .build();
    }

    @Override
    public TraceFetch fetch(String traceId) {
        if (traceId == null || !TRACE_ID.matcher(traceId).matches()) {
            return TraceFetch.failure(Status.INVALID, "TRACE_ID_INVALID");
        }
        if (!configured) {
            return TraceFetch.failure(Status.NOT_CONFIGURED, "ZIPKIN_NOT_CONFIGURED");
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v2/trace/" + traceId))
                .timeout(Duration.ofMillis(timeoutMs))
                .GET()
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 404) {
                return TraceFetch.failure(Status.NOT_FOUND, "ZIPKIN_TRACE_NOT_FOUND");
            }
            if (response.statusCode() != 200) {
                return TraceFetch.failure(Status.UNAVAILABLE, "ZIPKIN_HTTP_" + response.statusCode());
            }
            return parse(response.body());
        } catch (HttpTimeoutException e) {
            return TraceFetch.failure(Status.UNAVAILABLE, "ZIPKIN_TIMEOUT");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return TraceFetch.failure(Status.UNAVAILABLE, "ZIPKIN_INTERRUPTED");
        } catch (Exception e) {
            LOGGER.warn("Zipkin 读取失败（traceId={}）：{}", traceId, e.getClass().getSimpleName());
            return TraceFetch.failure(Status.UNAVAILABLE, "ZIPKIN_UNAVAILABLE");
        }
    }

    private TraceFetch parse(String body) {
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (Exception e) {
            return TraceFetch.failure(Status.UNAVAILABLE, "ZIPKIN_BAD_BODY");
        }
        if (root == null || !root.isArray()) {
            return TraceFetch.failure(Status.UNAVAILABLE, "ZIPKIN_BAD_BODY");
        }
        // 先按数值 timestamp（微秒）排序，再截断：ISO 字符串带/不带小数秒时字典序不等于时间序，
        // 拿字符串排序会把 0.5ms 的 span 排到 0ms 前面；按原序截断还会丢掉最早的 span。
        List<JsonNode> nodes = new ArrayList<>();
        root.forEach(nodes::add);
        nodes.sort(Comparator.comparingLong(node -> node.path("timestamp").asLong(Long.MAX_VALUE)));
        List<SpanView> spans = new ArrayList<>();
        int limit = Math.min(nodes.size(), maxSpans);
        for (int i = 0; i < limit; i++) {
            spans.add(normalize(nodes.get(i)));
        }
        return TraceFetch.ok(spans, nodes.size() > maxSpans);
    }

    private static SpanView normalize(JsonNode span) {
        String service = text(span.path("localEndpoint").path("serviceName"));
        if (service == null) {
            service = text(span.path("remoteEndpoint").path("serviceName"));
        }
        long micros = span.path("timestamp").asLong(0L);
        String startAt = micros > 0
                ? Instant.ofEpochSecond(micros / 1_000_000L, (micros % 1_000_000L) * 1_000L).toString()
                : null;
        long duration = Math.max(0L, span.path("duration").asLong(0L));
        return new SpanView(
                text(span.path("id")),
                text(span.path("parentId")),
                service == null ? "unknown" : service,
                text(span.path("name")),
                startAt,
                duration,
                text(span.path("kind")),
                tagsOf(span.path("tags")));
    }

    private static Map<String, String> tagsOf(JsonNode tagsNode) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (tagsNode == null || !tagsNode.isObject()) {
            return tags;
        }
        Iterator<Map.Entry<String, JsonNode>> iterator = tagsNode.fields();
        while (iterator.hasNext() && tags.size() < MAX_TAGS) {
            Map.Entry<String, JsonNode> entry = iterator.next();
            String key = entry.getKey();
            if (sensitive(key)) {
                continue;
            }
            String value = entry.getValue() == null ? "" : entry.getValue().asText("");
            if ("http.url".equalsIgnoreCase(key)) {
                value = stripQuery(value);
            }
            tags.put(key, truncate(value));
        }
        return tags;
    }

    private static boolean sensitive(String key) {
        String lower = key.toLowerCase();
        for (String part : SENSITIVE_KEY_PARTS) {
            if (lower.contains(part)) {
                return true;
            }
        }
        return false;
    }

    /** URL 的查询串可能带签名/令牌：只保留路径，⛔ 原样入库/上屏。 */
    private static String stripQuery(String value) {
        int cut = value.length();
        int query = value.indexOf('?');
        int fragment = value.indexOf('#');
        if (query >= 0) {
            cut = Math.min(cut, query);
        }
        if (fragment >= 0) {
            cut = Math.min(cut, fragment);
        }
        return value.substring(0, cut);
    }

    private static String truncate(String value) {
        return value.length() <= MAX_TAG_CHARS ? value : value.substring(0, MAX_TAG_CHARS) + "…";
    }

    private static String text(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? null : node.asText();
    }
}
