package com.dev.mall.admin.shared.observability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Elasticsearch 日志索引只读适配（L1e）。
 *
 * <p>配置：`mall.ops.log.store-url`（空 = 未配置，⛔ 编默认地址）、`store-index`
 * （默认 `ops-logs-*`）、`username/password`（Basic；只给一半 = 配置不完整，⛔ 裸发）、
 * `timeout-ms`。查询必须是至少一个关联标识，最终由 controller 校验。
 *
 * <p>只回白名单字段：原始 `message` 不进索引也不回传；`body_redacted` / `stack_trace` 截断。
 * 404/401/403/超时/5xx 分档；⛔ 把失败折成「没有日志」。
 */
@Component
public class ElasticLogStore implements LogStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(ElasticLogStore.class);
    private static final Pattern INDEX_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._*-]*$");
    private static final int MAX_BODY_CHARS = 4000;
    private static final List<String> ALLOWED_FIELDS = List.of(
            "@timestamp", "service", "level", "event_name", "order_id", "object_ref",
            "correlation_id", "run_id", "trace_id", "span_id", "message_id",
            "delivery_attempt_id", "error_code", "body_redacted", "stack_trace");

    private final String baseUrl;
    private final String index;
    private final String username;
    private final String password;
    private final long timeoutMs;
    private final ObjectMapper objectMapper;
    private final HttpClient http;
    private final String configError;

    public ElasticLogStore(@Value("${mall.ops.log.store-url:}") String storeUrl,
                           @Value("${mall.ops.log.store-index:ops-logs-*}") String index,
                           @Value("${mall.ops.log.username:}") String username,
                           @Value("${mall.ops.log.password:}") String password,
                           @Value("${mall.ops.log.timeout-ms:1500}") long timeoutMs,
                           ObjectMapper objectMapper) {
        this.baseUrl = normalizeUrl(storeUrl);
        this.index = index == null ? "" : index.trim();
        this.username = username == null ? "" : username.trim();
        this.password = password == null ? "" : password;
        this.timeoutMs = Math.max(100L, Math.min(timeoutMs, 10_000L));
        this.objectMapper = objectMapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(this.timeoutMs))
                .build();
        if (!this.index.isEmpty()
                && (!INDEX_PATTERN.matcher(this.index).matches() || this.index.contains(".."))) {
            this.configError = "LOG_INDEX_INVALID";
        } else if (!this.username.isEmpty() && this.password.isEmpty()) {
            this.configError = "LOG_STORE_CREDENTIALS_INCOMPLETE";
        } else {
            this.configError = null;
        }
    }

    @Override
    public LogFetch query(LogQuery query) {
        if (baseUrl.isEmpty()) {
            return LogFetch.failure(Status.NOT_CONFIGURED, "LOG_STORE_NOT_CONFIGURED");
        }
        if (configError != null) {
            return LogFetch.failure(Status.NOT_CONFIGURED, configError);
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/" + index + "/_search"))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json");
        if (!username.isEmpty()) {
            String token = Base64.getEncoder().encodeToString(
                    (username + ":" + password).getBytes(StandardCharsets.UTF_8));
            builder.header("Authorization", "Basic " + token);
        }
        String body = requestBody(query);
        HttpRequest request = builder.POST(
                HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        try {
            HttpResponse<String> response = http.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 404) {
                return LogFetch.failure(Status.NOT_FOUND, "LOG_INDEX_NOT_FOUND");
            }
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                return LogFetch.failure(Status.UNAVAILABLE, "LOG_STORE_FORBIDDEN");
            }
            if (response.statusCode() != 200) {
                return LogFetch.failure(Status.UNAVAILABLE, "LOG_STORE_HTTP_" + response.statusCode());
            }
            return parse(response.body());
        } catch (HttpTimeoutException e) {
            return LogFetch.failure(Status.UNAVAILABLE, "LOG_STORE_TIMEOUT");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return LogFetch.failure(Status.UNAVAILABLE, "LOG_STORE_INTERRUPTED");
        } catch (Exception e) {
            LOGGER.warn("日志查询失败（不影响其它读面）：{}", e.getClass().getSimpleName());
            return LogFetch.failure(Status.UNAVAILABLE, "LOG_STORE_UNAVAILABLE");
        }
    }

    private String requestBody(LogQuery query) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("size", Math.max(1, Math.min(query.limit(), 100)));
        root.put("track_total_hits", true);
        ObjectNode sort = root.putArray("sort").addObject();
        sort.putObject("@timestamp").put("order", "desc");
        ArrayNode filters = root.putObject("query").putObject("bool").putArray("filter");
        String from = blank(query.from()) ? Instant.now().minus(Duration.ofHours(24)).toString() : query.from();
        String to = blank(query.to()) ? Instant.now().toString() : query.to();
        filters.addObject().putObject("range").putObject("@timestamp").put("gte", from).put("lte", to);
        addTerm(filters, "order_id", query.orderId());
        addTerm(filters, "object_ref", query.objectRef());
        addTerm(filters, "correlation_id", query.correlationId());
        addTerm(filters, "run_id", query.runId());
        addTerm(filters, "trace_id", query.traceId());
        addTerm(filters, "level", query.level());
        addTerm(filters, "service", query.service());
        return root.toString();
    }

    private static void addTerm(ArrayNode filters, String field, String value) {
        if (blank(value)) {
            return;
        }
        filters.addObject().putObject("term").put(field, value.trim());
    }

    private LogFetch parse(String body) {
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (Exception e) {
            return LogFetch.failure(Status.UNAVAILABLE, "LOG_STORE_BAD_BODY");
        }
        JsonNode hits = root.path("hits");
        long total = totalOf(hits.path("total"));
        List<Map<String, Object>> items = new ArrayList<>();
        for (JsonNode hit : hits.path("hits")) {
            items.add(sourceRow(hit.path("_source")));
        }
        return LogFetch.ok(items, total);
    }

    private static long totalOf(JsonNode total) {
        if (total.isNumber()) {
            return total.asLong();
        }
        if (total.isObject()) {
            return total.path("value").asLong(0L);
        }
        return 0L;
    }

    private static Map<String, Object> sourceRow(JsonNode source) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (String field : ALLOWED_FIELDS) {
            JsonNode value = source.get(field);
            if (value == null || value.isNull()) {
                continue;
            }
            String text = value.asText();
            if (("body_redacted".equals(field) || "stack_trace".equals(field))
                    && text.length() > MAX_BODY_CHARS) {
                text = text.substring(0, MAX_BODY_CHARS) + "…";
            }
            row.put("@timestamp".equals(field) ? "timestamp" : field, text);
        }
        return row;
    }

    private static String normalizeUrl(String raw) {
        String value = raw == null ? "" : raw.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.isEmpty()) {
            return "";
        }
        try {
            URI uri = URI.create(value);
            return uri.getScheme() != null && uri.getHost() != null ? value : "";
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
