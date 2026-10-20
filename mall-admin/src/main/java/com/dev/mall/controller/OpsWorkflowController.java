package com.dev.mall.controller;

import com.dev.mall.component.MallAiOpsClient;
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
 * M12 跨域工作流的 **admin 网关代理口**（MO-M12wf-9 · 拍板件②）。
 *
 * <p>前端（Sa-Token 登录态）→ 本口 → mall-ai 的 {@code /ops/workflows} 三口（服务轨转发）。
 * 为什么由 mall-admin 代理而不是前端直连 mall-ai：与 §A 其余 {@code /ops/**} 口同一登录面、
 * 同一审计与权限边界；mall-ai 侧按**双轨**验内网令牌并采信随行的 {@code X-Mall-Actor}。
 *
 * <p>🔴 actor 取 Sa-Token 会话（{@code admin:{loginId}}），⛔ 请求体自报；
 * 🔴 本口**纯转发**：状态码 / {@code Location} / 信封原样回给前端，⛔ 不改写 mall-ai 的
 * 任何裁决（ 建 run 202、404/409/503 全透传）。
 */
@Controller
@Tag(name = "OpsWorkflowController", description = "M12 跨域工作流（代理 mall-ai）")
@RequestMapping("/ops/workflows")
// 🔴 R2（B-16）：与其余 /ops 控制器同一道开关 —— `mall.ops.enabled=false` 时整组路由不注册（404 语义），
//    否则关着 ops 面却独留三枚工作流代理口（还会去敲 mall-ai）。
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsWorkflowController {

    @Autowired
    private MallAiOpsClient aiOpsClient;

    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    private String actor() {
        return "admin:" + StpUtil.getLoginIdAsString();
    }

    /** mall-ai 的信封（{code,message,data}）原样转 Map —— 🔴 不再包一层（信封即前端契约）。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> toMap(MallAiOpsClient.AiResponse r) {
        return objectMapper.convertValue(r.body(), Map.class);
    }

    @Operation(summary = "建工作流 run（202 + Location；受理≠完成）")
    @RequestMapping(value = "", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> create(@RequestBody(required = false) Map<String, Object> body)
            throws Exception {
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
        MallAiOpsClient.AiResponse r = aiOpsClient.tick(actor(), runId, body);
        return ResponseEntity.status(r.status()).body(toMap(r));
    }

}
