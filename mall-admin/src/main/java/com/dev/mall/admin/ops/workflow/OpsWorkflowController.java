package com.dev.mall.admin.ops.workflow;

import com.dev.mall.common.dto.UserDto;
import com.dev.mall.admin.ops.common.OpsPermissionChecker;
import com.dev.mall.admin.shared.client.MallAiOpsClient;
import com.dev.mall.admin.auth.service.UmsAdminService;
import org.springframework.http.HttpStatus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import cn.dev33.satoken.stp.StpUtil;
import java.util.Map;

/**
 * 运维工作流的 mall-admin 代理接口：把前端（Sa-Token 登录态）的请求转发到 mall-ai 的
 * {@code /ops/workflows} 五个端点（建/列/详情/推进/人工跳过）。
 *
 * <p>由 mall-admin 代理而不是前端直连 mall-ai：与其他 {@code /ops/**} 接口共用同一登录面、
 * 同一审计与权限边界；mall-ai 侧校验内部令牌，并采信随行请求头 {@code X-Mall-Actor} 里的操作者标识。
 *
 * <p>操作者标识取自 Sa-Token 会话（{@code admin:{loginId}}），不信任请求体自报。
 * 本控制器纯转发：状态码 / {@code Location} / 响应信封原样回给前端，不改写 mall-ai 的任何裁决
 * （建 run 返回 202，404/409/503 全部透传）。
 */
@Controller
@Tag(name = "OpsWorkflowController", description = "M12 跨域工作流（代理 mall-ai）")
@RequestMapping("/ops/workflows")
// 与其余 /ops 控制器共用同一道开关：mall.ops.enabled=false 时整组路由不注册（表现为 404），
//    否则运营面板已关闭却独留三个工作流代理口，还会继续去请求 mall-ai。
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsWorkflowController {

    @Autowired
    private MallAiOpsClient aiOpsClient;

    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    @Autowired
    private UmsAdminService umsAdminService;

    /** 拒绝体与 mall-ai 信封同形（{code,message,data}），前端 `apis/workflow.ts` 按这一层读。 */
    private static Map<String, Object> opsDenied(int code, String message) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("code", code);
        m.put("message", message);
        m.put("data", null);
        return m;
    }

    private String actor() {
        return "admin:" + StpUtil.getLoginIdAsString();
    }

    /** mall-ai 的响应信封（{code,message,data}）原样转 Map，不再包一层：该信封本身就是前端契约。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> toMap(MallAiOpsClient.AiResponse r) {
        return objectMapper.convertValue(r.body(), Map.class);
    }

    @Operation(summary = "建工作流 run（202 + Location；受理≠完成）")
    @RequestMapping(value = "", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> create(@RequestBody(required = false) Map<String, Object> body)
            throws Exception {
        // 🔴 MO-Fix-K：同 repair-plan 家族的资源位校验；拒绝体与 mall-ai 信封同形（前端按 {code,message,data} 读）
        UserDto opsUser = umsAdminService.getCurrentUserDto();
        if (opsUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(opsDenied(401, "OPS_LOGIN_REQUIRED: 未取到后台登录态"));
        }
        if (!OpsPermissionChecker.granted(opsUser, OpsPermissionChecker.Kind.EXECUTE)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(opsDenied(403, OpsPermissionChecker.denyMessage()));
        }
        // actor 在进入 proxy 前解析：登录态异常不是“下游不可用”，不能被 503 兜底吞掉。
        final String actor = actor();
        return proxy(() -> aiOpsClient.create(actor, body));
    }

    @Operation(summary = "列工作流 run（只读）")
    @RequestMapping(value = "", method = RequestMethod.GET)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> list() {
        final String actor = actor();
        return proxy(() -> aiOpsClient.list(actor));
    }

    @Operation(summary = "工作流详情（run + steps，只读）")
    @RequestMapping(value = "/{runId}", method = RequestMethod.GET)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> detail(@PathVariable("runId") long runId) {
        final String actor = actor();
        return proxy(() -> aiOpsClient.detail(actor, runId));
    }

    @Operation(summary = "推进一步（复用 mall-ai 编排循环；⛔ 不新增执行语义）")
    @RequestMapping(value = "/{runId}/tick", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> tick(@PathVariable("runId") long runId,
                                                    @RequestBody(required = false) Map<String, Object> body)
            throws Exception {
        // 🔴 MO-Fix-K：同 repair-plan 家族的资源位校验；拒绝体与 mall-ai 信封同形（前端按 {code,message,data} 读）
        UserDto opsUser = umsAdminService.getCurrentUserDto();
        if (opsUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(opsDenied(401, "OPS_LOGIN_REQUIRED: 未取到后台登录态"));
        }
        if (!OpsPermissionChecker.granted(opsUser, OpsPermissionChecker.Kind.EXECUTE)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(opsDenied(403, OpsPermissionChecker.denyMessage()));
        }
        final String actor = actor();
        return proxy(() -> aiOpsClient.tick(actor, runId, body));
    }

    @Operation(summary = "人工跳过非可执行步骤（T3 L3 禁用的人工签字绕行）")
    @RequestMapping(value = "/{runId}/steps/{stepNo}/skip", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> skipStep(
            @PathVariable("runId") long runId,
            @PathVariable("stepNo") int stepNo,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) Map<String, Object> body) {
        UserDto opsUser = umsAdminService.getCurrentUserDto();
        if (opsUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(opsDenied(401, "OPS_LOGIN_REQUIRED: 未取到后台登录态"));
        }
        if (!OpsPermissionChecker.granted(opsUser, OpsPermissionChecker.Kind.EXECUTE)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(opsDenied(403, OpsPermissionChecker.denyMessage()));
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return ResponseEntity.badRequest().body(opsDenied(400, "IDEMPOTENCY_KEY_REQUIRED"));
        }
        final String actor = actor();
        return proxy(() -> aiOpsClient.skipStep(actor, runId, stepNo, idempotencyKey, body));
    }

    /**
     * 转发 + 下游不可用兜底（对齐 {@link OpsRunbookController} 的 proxy 家族形状）：
     * mall-ai 的裁决原样透传；连不上（连接拒绝/超时/IO）时不让 {@code ConnectException}
     * 裸冒成容器的 500 错误体（stage2 评测 D9 现证 runbook=503 信封而 workflows=裸 500 的
     * 形状分化），统一降级为 503 业务信封，前端按 {@code data.reason} 识别。
     */
    private ResponseEntity<Map<String, Object>> proxy(AiCall call) {
        MallAiOpsClient.AiResponse r;
        try {
            r = call.execute();
        } catch (Exception e) {
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("reason", "workflow-proxy-unavailable");
            data.put("message", "工作流代理不可用");
            Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("code", 503);
            body.put("message", "工作流代理不可用");
            body.put("data", data);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
        }
        ResponseEntity.BodyBuilder b = ResponseEntity.status(r.status());
        if (r.location() != null) {
            b.header("Location", r.location());
        }
        return b.body(toMap(r));
    }

    @FunctionalInterface
    private interface AiCall {
        MallAiOpsClient.AiResponse execute() throws Exception;
    }

}
