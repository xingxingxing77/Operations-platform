package com.dev.mall.admin.ops.quality;

import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.admin.shared.client.MallAiOpsClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * 规则质量账本只读代理：浏览器只打 admin，admin 带内部令牌转给 mall-ai 的只读聚合口。
 *
 * <p>只读：{@code GET /ops/quality/ledger?days=30}。口径与离线 CLI（{@code jobs/ops_quality_ledger.py}）
 * 共用 {@code app/ops_quality.py}；时间窗只按天，非法参数返回 400，上游/数据库不可用返回 503，
 * 不把失败折成“没有规则”或全 0。
 */
@Controller
@Hidden
@Tag(name = "OpsQualityController", description = "规则质量账本只读代理")
@RequestMapping("/ops/quality")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsQualityController {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int DEFAULT_DAYS = 30;
    private static final int MAX_DAYS = 365;

    private final MallAiOpsClient aiClient;

    public OpsQualityController(MallAiOpsClient aiClient) {
        this.aiClient = aiClient;
    }

    @Operation(summary = "规则质量账本（按规则汇总事件/检出/误报/确认率/平均修复耗时）")
    @RequestMapping(value = "/ledger", method = RequestMethod.GET)
    @ResponseBody
    public ResponseEntity<JsonNode> ledger(
            @RequestParam(value = "days", required = false, defaultValue = "30") int days) {
        if (days < 1 || days > MAX_DAYS) {
            return error(400, "QUALITY_WINDOW_INVALID", "days 必须是 1~" + MAX_DAYS + " 的整数");
        }
        try {
            MallAiOpsClient.AiResponse response = aiClient.qualityLedger(actor(), days);
            JsonNode body = response.body() == null ? JSON.nullNode() : response.body();
            return ResponseEntity.status(response.status()).body(body);
        } catch (Exception e) {
            return error(503, "QUALITY_LEDGER_UNAVAILABLE", "质量账本暂不可用，请稍后重试");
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

    private static ResponseEntity<JsonNode> error(int status, String reason, String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("code", status);
        body.put("message", message);
        ObjectNode data = body.putObject("data");
        data.put("reason", reason);
        data.put("message", message);
        return ResponseEntity.status(status).body(body);
    }
}
