package com.dev.mall.controller;

import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.AiOperationsPermission;
import com.dev.mall.component.MallAiOpsClient;
import com.dev.mall.service.UmsAdminService;
import org.springframework.http.HttpStatus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import cn.dev33.satoken.stp.StpUtil;
import java.util.Map;

/**
 * 运维工作流的 mall-admin 代理接口：把前端（Sa-Token 登录态）的请求转发到 mall-ai 的
 * {@code /ops/workflows} 三个端点。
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
        if (!AiOperationsPermission.granted(opsUser)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(opsDenied(403, AiOperationsPermission.denyMessage()));
        }
        MallAiOpsClient.AiResponse r = aiOpsClient.create(actor(), body);
        ResponseEntity.BodyBuilder b = ResponseEntity.status(r.status());
        if (r.location() != null) {
            b.header("Location", r.location());
        }
        return b.body(toMap(r));
    }

    @Operation(summary = "列工作流 run（只读）")
    @RequestMapping(value = "", method = RequestMethod.GET)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> list() throws Exception {
        MallAiOpsClient.AiResponse r = aiOpsClient.list(actor());
        return ResponseEntity.status(r.status()).body(toMap(r));
    }

    @Operation(summary = "工作流详情（run + steps，只读）")
    @RequestMapping(value = "/{runId}", method = RequestMethod.GET)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> detail(@PathVariable("runId") long runId) throws Exception {
        MallAiOpsClient.AiResponse r = aiOpsClient.detail(actor(), runId);
        return ResponseEntity.status(r.status()).body(toMap(r));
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
        if (!AiOperationsPermission.granted(opsUser)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(opsDenied(403, AiOperationsPermission.denyMessage()));
        }
        MallAiOpsClient.AiResponse r = aiOpsClient.tick(actor(), runId, body);
        return ResponseEntity.status(r.status()).body(toMap(r));
    }

}
