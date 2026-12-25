package com.dev.mall.admin.ops.runbook;

import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.admin.shared.client.MallAiOpsClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * L6-3 诊断知识库的鉴权代理：浏览器只打 admin，admin 带内部令牌打 mall-ai，
 * mall-ai 再查 ES。浏览器拿不到内部令牌，也不能直连 ES。
 *
 * <p>只读：`GET /ops/runbook/search` 与 `GET /ops/runbook/chunks/{chunkId}`；没有写口。
 * 上游状态码原样透传（400 参数 / 404 未知块 / 409 版本变化 / 410 撤稿或过期 / 503 检索不可用），
 * 调用方据 `data.reason` 区分原因，⛔ 把失败折成"没有命中"。
 */
@Controller
@Hidden
@Tag(name = "OpsRunbookController", description = "诊断知识库只读代理（L6-3）")
@RequestMapping("/ops/runbook")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsRunbookController {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_QUERY_CHARS = 256;
    private static final int MAX_PAGE_SIZE = 50;
    private static final int MAX_DEEP_PAGING = 500;

    @Autowired
    private MallAiOpsClient aiClient;

    @Operation(summary = "知识库检索（BM25；分页 ≤50，深分页 ≤500）")
    @RequestMapping(value = "/search", method = RequestMethod.GET)
    @ResponseBody
    public ResponseEntity<JsonNode> search(
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "page", required = false, defaultValue = "1") int page,
            @RequestParam(value = "page_size", required = false, defaultValue = "20") int pageSize,
            @RequestParam(value = "index_revision", required = false) String indexRevision) {
        if (q == null || q.trim().isEmpty() || q.trim().length() > MAX_QUERY_CHARS) {
            return error(400, "invalid-query", "q 必填且 ≤" + MAX_QUERY_CHARS + " 字符");
        }
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            return error(400, "invalid-paging", "page≥1 且 1≤page_size≤" + MAX_PAGE_SIZE);
        }
        if ((long) (page - 1) * pageSize + pageSize > MAX_DEEP_PAGING) {
            return error(400, "deep-paging", "from+size 不得超过 " + MAX_DEEP_PAGING);
        }
        StringBuilder qs = new StringBuilder("q=").append(encode(q.trim()))
                .append("&page=").append(page)
                .append("&page_size=").append(pageSize);
        if (indexRevision != null && !indexRevision.isBlank()) {
            qs.append("&index_revision=").append(encode(indexRevision.trim()));
        }
        return proxy(() -> aiClient.runbookSearch(actor(), qs.toString()));
    }

    @Operation(summary = "知识库块详情（撤稿 410 / 过期 410 / 版本变化 409）")
    @RequestMapping(value = "/chunks/{chunkId}", method = RequestMethod.GET)
    @ResponseBody
    public ResponseEntity<JsonNode> chunk(
            @PathVariable("chunkId") String chunkId,
            @RequestParam(value = "version", required = false) String version,
            @RequestParam(value = "index_revision", required = false) String indexRevision) {
        if (chunkId == null || chunkId.isBlank() || chunkId.length() > 191) {
            return error(400, "invalid-chunk-id", "chunkId 非法");
        }
        StringBuilder qs = new StringBuilder();
        if (version != null && !version.isBlank()) {
            qs.append("version=").append(encode(version.trim()));
        }
        if (indexRevision != null && !indexRevision.isBlank()) {
            if (qs.length() > 0) {
                qs.append('&');
            }
            qs.append("index_revision=").append(encode(indexRevision.trim()));
        }
        String query = qs.toString();
        return proxy(() -> aiClient.runbookChunk(actor(), encode(chunkId), query));
    }

    private ResponseEntity<JsonNode> proxy(ProxyCall call) {
        try {
            MallAiOpsClient.AiResponse response = call.execute();
            JsonNode body = response.body() == null ? JSON.nullNode() : response.body();
            return ResponseEntity.status(response.status()).body(body);
        } catch (Exception e) {
            return error(503, "runbook-proxy-unavailable", "知识库代理不可用");
        }
    }

    private static String actor() {
        try {
            return "admin:" + StpUtil.getLoginIdAsString();
        } catch (Exception e) {
            // /ops/** 已在登录拦截范围内；单元测试/内部调用没有 Sa-Token 上下文时用服务身份，⛔ 伪造用户
            return "svc:admin-proxy";
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static ResponseEntity<JsonNode> error(int status, String reason, String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("code", status);
        body.put("message", message);
        ObjectNode data = body.putObject("data");
        data.put("reason", reason);
        data.put("message", message);
        return ResponseEntity.status(status).body(body);
    }

    @FunctionalInterface
    private interface ProxyCall {
        MallAiOpsClient.AiResponse execute() throws Exception;
    }
}
