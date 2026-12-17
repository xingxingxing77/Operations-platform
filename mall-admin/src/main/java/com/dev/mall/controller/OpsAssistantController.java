package com.dev.mall.controller;

import cn.dev33.satoken.stp.StpUtil;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.component.MallAiOpsClient;
import com.dev.mall.ops.ActionRegistry;
import com.dev.mall.ops.OpsDiagnosisService;
import com.dev.mall.ops.OpsIncidentService;
import com.dev.mall.ops.OpsObservabilityService;
import com.dev.mall.ops.OpsRepairPlanService;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MallOps 只读运维助手代理接口（X-P2）。
 *
 * <p>两个端点：{@code GET /ops/assistant/options} 回读配置驱动的 Agent/模型选项；
 * {@code POST /ops/assistant/chat} 做只读问答。admin 负责登录态与上下文校验（计划/事件/
 * 诊断运行/订单必须真实存在、互相关联、类型合法），再按白名单裁剪上下文、构造可跳转证据，
 * 通过 {@link MallAiOpsClient} 转发到 mall-ai 的只读问答口。
 *
 * <p>边界：本类不写库、不保存用户问题或模型回复原文、无审批/执行/建计划入口；
 * 模型建议动作必须命中 {@link ActionRegistry} 注册表，未注册动作在 admin 与 mall-ai 两侧
 * 都会被过滤。mall-ai 不可用/超时/未配置时返回固定 503 降级体，⛔ 不编造回答。
 */
@Controller
@Hidden
@Tag(name = "OpsAssistantController", description = "MallOps 只读运维助手（X-P2）")
@RequestMapping("/ops/assistant")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsAssistantController {

    private static final Logger LOGGER = LoggerFactory.getLogger("com.dev.mall.controller.OpsAssistantController");

    private static final int MAX_MESSAGE_CHARS = 2000;
    private static final int MAX_ID_TEXT = 64;
    private static final int MAX_CONTEXT_STR = 500;
    private static final int MAX_CONTEXT_ITEMS = 20;
    private static final int MAX_CONTEXT_DEPTH = 4;
    private static final int MAX_EVIDENCE = 8;
    private static final String DEFAULT_AGENT = "sre-readonly";
    private static final Set<String> AGENT_IDS = Set.of(DEFAULT_AGENT);
    private static final String UNAVAILABLE = "ASSISTANT_UNAVAILABLE";

    private final OpsRepairPlanService planService;
    private final OpsIncidentService incidentService;
    private final OpsDiagnosisService diagnosisService;
    private final OpsObservabilityService observabilityService;
    private final MallAiOpsClient aiClient;
    private final ActionRegistry actionRegistry;
    private final ObjectMapper objectMapper;

    public OpsAssistantController(OpsRepairPlanService planService,
                                  OpsIncidentService incidentService,
                                  OpsDiagnosisService diagnosisService,
                                  OpsObservabilityService observabilityService,
                                  MallAiOpsClient aiClient,
                                  ActionRegistry actionRegistry,
                                  ObjectMapper objectMapper) {
        this.planService = planService;
        this.incidentService = incidentService;
        this.diagnosisService = diagnosisService;
        this.observabilityService = observabilityService;
        this.aiClient = aiClient;
        this.actionRegistry = actionRegistry;
        this.objectMapper = objectMapper;
    }

    /** 返回可选的 Agent 与模型；mall-ai 不可达时返回 available=false 的固定降级选项，不编造模型。 */
    @Operation(summary = "只读运维助手选项（Agent/模型配置回读）")
    @RequestMapping(value = "/options", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> options() {
        String actor = actor();
        if (actor == null) {
            return CommonResult.failed(401L, "ASSISTANT_LOGIN_REQUIRED: 未取到后台登录态", null);
        }
        try {
            MallAiOpsClient.AiResponse r = aiClient.assistantOptions(actor);
            Map<String, Object> upstream = successData(r);
            if (upstream != null) {
                return CommonResult.success(safeOptions(upstream));
            }
            LOGGER.warn("assistant options upstream status={} code={}", r.status(), bodyCode(r));
        } catch (Exception e) {
            LOGGER.warn("assistant options proxy failed: {}", typeName(e));
        }
        return CommonResult.success(fallbackOptions());
    }

    /** 只读问答：校验并裁剪上下文，转发 mall-ai，再校验步骤动作并附带服务端证据返回。 */
    @Operation(summary = "只读运维助手问答（基于已校验上下文）")
    @RequestMapping(value = "/chat", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> chat(@RequestBody(required = false) Map<String, Object> body) {
        String actor = actor();
        if (actor == null) {
            return CommonResult.failed(401L, "ASSISTANT_LOGIN_REQUIRED: 未取到后台登录态", null);
        }
        if (body == null) {
            return CommonResult.failed(400L, "ASSISTANT_MESSAGE_INVALID: 请求体必须是对象", null);
        }
        Object rawMessage = body.get("message");
        if (!(rawMessage instanceof String) || ((String) rawMessage).isBlank()
                || ((String) rawMessage).length() > MAX_MESSAGE_CHARS) {
            return CommonResult.failed(400L, "ASSISTANT_MESSAGE_INVALID: message 必须是 1~2000 字符", null);
        }
        String message = ((String) rawMessage).strip();

        ContextRequest req;
        try {
            req = parseContext(body.get("context"));
        } catch (ContextError e) {
            return CommonResult.failed(e.code, e.getMessage(), null);
        }

        ContextSnapshot snap;
        try {
            snap = resolveContext(req);
        } catch (ContextError e) {
            return CommonResult.failed(e.code, e.getMessage(), null);
        }

        Map<String, Object> opts;
        try {
            opts = successData(aiClient.assistantOptions(actor));
        } catch (Exception e) {
            LOGGER.warn("assistant chat options proxy failed: {}", typeName(e));
            opts = null;
        }
        if (opts == null || !Boolean.TRUE.equals(opts.get("available"))) {
            return degraded(503L, UNAVAILABLE, snap, requestedAgent(body), requestedModel(body));
        }

        // 登录后按 options 真实配置校验选择；错误只回固定码，不探测模型名。
        Object rawAgent = body.get("agent");
        String agent;
        if (rawAgent == null) {
            agent = stringOrNull(opts.get("default_agent"));
        } else if (rawAgent instanceof String s && !s.isBlank()) {
            agent = s.strip();
        } else {
            return CommonResult.failed(400L, "ASSISTANT_SELECTION_INVALID: agent 必须是已配置的 Agent", null);
        }
        if (agent == null || !AGENT_IDS.contains(agent) || !inIds(opts.get("agents"), agent)) {
            return CommonResult.failed(400L, "ASSISTANT_SELECTION_INVALID: agent 必须是已配置的 Agent", null);
        }
        Object rawModel = body.get("model");
        String model;
        if (rawModel == null) {
            model = stringOrNull(opts.get("default_model"));
        } else if (rawModel instanceof String s && !s.isBlank()) {
            model = s.strip();
        } else {
            return CommonResult.failed(400L, "ASSISTANT_SELECTION_INVALID: model 必须是已配置的模型", null);
        }
        if (model == null || !inIds(opts.get("models"), model)) {
            return CommonResult.failed(400L, "ASSISTANT_SELECTION_INVALID: model 必须是已配置的模型", null);
        }

        Set<String> allowedActions = registeredActions();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("message", message);
        payload.put("context", snap.snapshot);
        payload.put("agent", agent);
        payload.put("model", model);
        payload.put("allowed_actions", new ArrayList<>(allowedActions));

        MallAiOpsClient.AiResponse resp;
        try {
            resp = aiClient.assistantChat(actor, payload);
        } catch (Exception e) {
            LOGGER.warn("assistant chat proxy failed: {}", typeName(e));
            return degraded(503L, UNAVAILABLE, snap, agent, model);
        }
        Map<String, Object> upstream = successData(resp);
        if (upstream == null) {
            int status = resp.status();
            int code = bodyCode(resp);
            if (status == 429 || code == 429) {
                LOGGER.info("assistant chat upstream rate limited");
                return degraded(429L, "ASSISTANT_RATE_LIMITED", snap, agent, model);
            }
            if (status == 400 || status == 409) {
                return CommonResult.failed(status,
                        resp.body() == null ? "ASSISTANT_SELECTION_INVALID" : resp.body().path("message").asText("ASSISTANT_SELECTION_INVALID"),
                        null);
            }
            LOGGER.warn("assistant chat upstream status={} code={}", status, code);
            return degraded(503L, UNAVAILABLE, snap, agent, model);
        }
        Object replyObj = upstream.get("reply");
        if (!(replyObj instanceof String reply) || reply.isBlank()) {
            LOGGER.warn("assistant chat upstream returned empty reply");
            return degraded(503L, UNAVAILABLE, snap, agent, model);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reply", reply);
        data.put("reply_truncated", Boolean.TRUE.equals(upstream.get("reply_truncated")));
        data.put("context", snap.requested);
        data.put("evidence", snap.evidence);
        data.put("suggested_steps", filterSteps(upstream.get("suggested_steps"), allowedActions));
        data.put("agent", stringOrNull(upstream.get("agent")) == null ? agent : upstream.get("agent"));
        data.put("model", stringOrNull(upstream.get("model")) == null ? model : upstream.get("model"));
        data.put("degraded", false);
        data.put("error_code", null);
        LOGGER.info("assistant chat context_keys={} reply_len={} steps={} model={}",
                snap.requested.keySet(), reply.length(),
                ((List<?>) data.get("suggested_steps")).size(), data.get("model"));
        return CommonResult.success(data);
    }

    // ------------------------------------------------------------------
    // 上下文校验与组装
    // ------------------------------------------------------------------

    static ContextRequest parseContext(Object raw) {
        ContextRequest req = new ContextRequest();
        if (raw == null) {
            return req;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw new ContextError(400L, "ASSISTANT_CONTEXT_INVALID: context 必须是对象");
        }
        if (map.containsKey("plan_id") && map.get("plan_id") != null) {
            req.planId = parseId(map.get("plan_id"), "plan_id");
        }
        if (map.containsKey("run_id") && map.get("run_id") != null) {
            req.runId = parseId(map.get("run_id"), "run_id");
        }
        if (map.containsKey("incident_no") && map.get("incident_no") != null) {
            req.incidentNo = parseTextId(map.get("incident_no"), "incident_no");
        }
        if (map.containsKey("order_sn") && map.get("order_sn") != null) {
            req.orderSn = parseTextId(map.get("order_sn"), "order_sn");
        }
        return req;
    }

    private static Long parseId(Object value, String field) {
        if (!(value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte)) {
            throw new ContextError(400L, "ASSISTANT_CONTEXT_INVALID: " + field + " 必须是正整数");
        }
        long id = ((Number) value).longValue();
        if (id <= 0) {
            throw new ContextError(400L, "ASSISTANT_CONTEXT_INVALID: " + field + " 必须是正整数");
        }
        return id;
    }

    private static String parseTextId(Object value, String field) {
        if (!(value instanceof String s) || s.isBlank() || s.strip().length() > MAX_ID_TEXT) {
            throw new ContextError(400L, "ASSISTANT_CONTEXT_INVALID: " + field + " 必须是 1~64 字符字符串");
        }
        return s.strip();
    }

    @SuppressWarnings("unchecked")
    private ContextSnapshot resolveContext(ContextRequest req) {
        ContextSnapshot snap = new ContextSnapshot();
        Map<String, Object> planData = null;
        Map<String, Object> incidentData = null;
        Map<String, Object> runData = null;
        Map<String, Object> orderData = null;

        if (req.planId != null) {
            CommonResult<Map<String, Object>> r = planService.repairPlanDetail(req.planId);
            checkRead(r, "修复计划");
            planData = r.getData();
        }
        if (req.incidentNo != null) {
            CommonResult<Map<String, Object>> r = incidentService.detail(req.incidentNo);
            checkRead(r, "异常事件");
            incidentData = r.getData();
        }
        if (req.runId != null) {
            CommonResult<Map<String, Object>> r = diagnosisService.detail(req.runId);
            checkRead(r, "诊断运行");
            runData = r.getData();
        }
        if (req.orderSn != null) {
            CommonResult<Map<String, Object>> r = observabilityService.resolve(req.orderSn, null, null);
            if (r.getCode() == 409L) {
                throw new ContextError(409L, "ASSISTANT_CONTEXT_MISMATCH: order_sn 命中多个订单");
            }
            checkRead(r, "订单");
            orderData = r.getData();
        }

        // 计划与事件同时给出时必须互相属于：不一致回 409，不把无关对象拼给模型。
        if (planData != null && req.incidentNo != null) {
            Map<String, Object> plan = asMap(planData.get("plan"));
            String linkedIncident = plan == null ? null : stringOrNull(plan.get("incident_no"));
            if (!req.incidentNo.equals(linkedIncident)) {
                throw new ContextError(409L, "ASSISTANT_CONTEXT_MISMATCH: 修复计划不属于该事件");
            }
        }

        if (req.planId != null) {
            snap.requested.put("plan_id", req.planId);
        }
        if (req.incidentNo != null) {
            snap.requested.put("incident_no", req.incidentNo);
        }
        if (req.runId != null) {
            snap.requested.put("run_id", req.runId);
        }
        if (req.orderSn != null) {
            snap.requested.put("order_sn", req.orderSn);
        }

        Map<String, Object> snapshot = new LinkedHashMap<>();
        if (planData != null) {
            snapshot.put("plan", planSnapshot(planData));
        }
        if (incidentData != null) {
            snapshot.put("incident", incidentSnapshot(incidentData));
        }
        if (runData != null) {
            snapshot.put("diagnosis", diagnosisSnapshot(runData));
        }
        if (orderData != null) {
            snapshot.put("order", orderSnapshot(orderData));
        }
        snap.snapshot = boundedMap(snapshot, 0);

        if (req.planId != null) {
            addEvidence(snap, "plan", String.valueOf(req.planId), "修复计划 #" + req.planId,
                    "/ops/repairs?planId=" + req.planId);
            if (planData != null && !asList(planData.get("status_history")).isEmpty()) {
                addEvidence(snap, "audit", String.valueOf(req.planId), "计划 #" + req.planId + " 审计轨迹",
                        "/ops/repairs?planId=" + req.planId + "&tab=audit");
            }
        }
        if (req.incidentNo != null) {
            addEvidence(snap, "incident", req.incidentNo, "异常事件 " + req.incidentNo,
                    "/ops/incidents?keyword=" + encode(req.incidentNo));
        }
        if (req.runId != null) {
            addEvidence(snap, "diagnosis", String.valueOf(req.runId), "诊断运行 #" + req.runId,
                    "/ops/diagnosis?runId=" + req.runId);
        }
        if (req.orderSn != null) {
            addEvidence(snap, "order", req.orderSn, "订单 " + req.orderSn,
                    "/ops/trace?orderSn=" + encode(req.orderSn));
        }
        return snap;
    }

    private void checkRead(CommonResult<Map<String, Object>> r, String label) {
        if (r == null) {
            throw new ContextError(503L, UNAVAILABLE + ": " + label + "读取失败");
        }
        if (r.getCode() == 404L) {
            throw new ContextError(404L, "ASSISTANT_CONTEXT_NOT_FOUND: " + label + "不存在");
        }
        if (r.getCode() != 200L || r.getData() == null) {
            throw new ContextError(503L, UNAVAILABLE + ": " + label + "读取失败");
        }
    }

    private Map<String, Object> planSnapshot(Map<String, Object> planData) {
        Map<String, Object> plan = asMap(planData.get("plan"));
        Map<String, Object> out = new LinkedHashMap<>();
        if (plan != null) {
            copyKeys(plan, out, "id", "incident_no", "action", "params", "preconditions", "risk_level",
                    "status", "reason", "version");
        }
        copyKeys(planData, out, "domain", "incident_title", "incident_severity", "incident_status",
                "order_id", "order_sn", "approved_at", "latest_execution_id", "latest_execution_status",
                "latest_execution_outcome_code", "latest_execution_finished_at", "command_digest",
                "dry_run_supported", "approval_required");
        return out;
    }

    private Map<String, Object> incidentSnapshot(Map<String, Object> incidentData) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> incident = asMap(incidentData.get("incident"));
        if (incident != null) {
            copyKeys(incident, out, "id", "incident_no", "title", "description", "type", "severity",
                    "status", "domain", "order_id", "order_sn", "detected_at", "resolved_at", "source");
        }
        Map<String, Object> latestPlan = asMap(incidentData.get("latest_plan"));
        if (latestPlan != null) {
            Map<String, Object> p = new LinkedHashMap<>();
            copyKeys(latestPlan, p, "id", "action", "status", "risk_level", "version", "create_time");
            out.put("latest_plan", p);
        }
        Map<String, Object> latestDiagnosis = asMap(incidentData.get("latest_diagnosis"));
        if (latestDiagnosis != null) {
            Map<String, Object> d = new LinkedHashMap<>();
            copyKeys(latestDiagnosis, d, "id", "status", "model_version", "diagnosis", "create_time");
            out.put("latest_diagnosis", d);
        }
        return out;
    }

    private Map<String, Object> diagnosisSnapshot(Map<String, Object> runData) {
        Map<String, Object> out = new LinkedHashMap<>();
        copyKeys(runData, out, "run_id", "status", "hypotheses", "missing_evidence", "diagnosis",
                "step_trace", "model_version", "create_time", "finished_at", "terminal_reason");
        return out;
    }

    private Map<String, Object> orderSnapshot(Map<String, Object> orderData) {
        Map<String, Object> out = new LinkedHashMap<>();
        copyKeys(orderData, out, "order_sn", "resolution", "order_id", "candidates");
        return out;
    }

    private static void copyKeys(Map<String, Object> src, Map<String, Object> dst, String... keys) {
        if (src == null) {
            return;
        }
        for (String key : keys) {
            if (src.containsKey(key)) {
                dst.put(key, src.get(key));
            }
        }
    }

    private void addEvidence(ContextSnapshot snap, String type, String id, String label, String ref) {
        if (snap.evidence.size() >= MAX_EVIDENCE) {
            return;
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", type);
        item.put("id", id);
        item.put("label", label);
        item.put("ref", ref);
        snap.evidence.add(item);
    }

    // ------------------------------------------------------------------
    // 上游响应解析与降级
    // ------------------------------------------------------------------

    private Map<String, Object> successData(MallAiOpsClient.AiResponse r) {
        if (r == null || r.status() != 200) {
            return null;
        }
        JsonNode body = r.body();
        if (body == null || !body.isObject() || body.path("code").asInt(-1) != 200) {
            return null;
        }
        JsonNode data = body.path("data");
        if (!data.isObject()) {
            return null;
        }
        return objectMapper.convertValue(data, Map.class);
    }

    private static int bodyCode(MallAiOpsClient.AiResponse r) {
        if (r == null || r.body() == null || !r.body().isObject()) {
            return -1;
        }
        return r.body().path("code").asInt(-1);
    }

    private Map<String, Object> safeOptions(Map<String, Object> upstream) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean available = Boolean.TRUE.equals(upstream.get("available"));
        out.put("available", available);
        Object reason = upstream.get("reason");
        out.put("reason", reason == null ? null : String.valueOf(reason));
        out.put("agents", upstream.get("agents") instanceof List<?> l ? l : List.of());
        List<?> models = upstream.get("models") instanceof List<?> l ? l : List.of();
        out.put("models", available ? models : List.of());
        String defaultAgent = stringOrNull(upstream.get("default_agent"));
        out.put("default_agent", available || defaultAgent == null ? defaultAgent : defaultAgent);
        out.put("default_model", available ? stringOrNull(upstream.get("default_model")) : null);
        return out;
    }

    static Map<String, Object> fallbackOptions() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", false);
        out.put("reason", UNAVAILABLE);
        out.put("agents", List.of());
        out.put("models", List.of());
        out.put("default_agent", null);
        out.put("default_model", null);
        return out;
    }

    private CommonResult<Map<String, Object>> degraded(long code, String errorCode, ContextSnapshot snap,
                                                       String agent, String model) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reply", null);
        data.put("reply_truncated", false);
        data.put("context", snap.requested);
        data.put("evidence", snap.evidence);
        data.put("suggested_steps", List.of());
        data.put("agent", agent);
        data.put("model", model);
        data.put("degraded", true);
        data.put("error_code", errorCode);
        String message = code == 429L ? "ASSISTANT_RATE_LIMITED" : UNAVAILABLE;
        return CommonResult.failed(code, message, data);
    }

    private Set<String> registeredActions() {
        Set<String> names = new LinkedHashSet<>();
        for (Map<String, Object> item : actionRegistry.list()) {
            Object n = item.get("name");
            if (n != null && !n.toString().isBlank()) {
                names.add(n.toString());
            }
        }
        return names;
    }

    static List<Map<String, Object>> filterSteps(Object raw, Set<String> allowed) {
        List<Map<String, Object>> steps = new ArrayList<>();
        if (!(raw instanceof List<?> list)) {
            return steps;
        }
        for (Object item : list) {
            if (steps.size() >= 8) {
                break;
            }
            if (!(item instanceof Map<?, ?> m)) {
                continue;
            }
            Object labelObj = m.get("label");
            if (!(labelObj instanceof String label) || label.isBlank() || label.strip().length() > 200) {
                continue;
            }
            Map<String, Object> step = new LinkedHashMap<>();
            step.put("label", label.strip());
            step.put("read_only", true);
            Object actionObj = m.get("action");
            if (actionObj != null) {
                String action = actionObj.toString().strip();
                if (action.isEmpty() || !allowed.contains(action)) {
                    // 未注册动作整条过滤，不把未授权动作名回给前端。
                    continue;
                }
                step.put("action", action);
            }
            steps.add(step);
        }
        return steps;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private String actor() {
        try {
            if (!StpUtil.isLogin()) {
                return null;
            }
            return "admin:" + StpUtil.getLoginIdAsString();
        } catch (Exception e) {
            return null;
        }
    }

    private String requestedAgent(Map<String, Object> body) {
        Object v = body.get("agent");
        return v instanceof String s && !s.isBlank() ? s.strip() : DEFAULT_AGENT;
    }

    private String requestedModel(Map<String, Object> body) {
        Object v = body.get("model");
        return v instanceof String s && !s.isBlank() ? s.strip() : null;
    }

    private static boolean inIds(Object list, String id) {
        if (!(list instanceof List<?> items)) {
            return false;
        }
        for (Object item : items) {
            if (item instanceof Map<?, ?> m) {
                Object candidate = m.get("id");
                if (candidate != null && id.equals(candidate.toString())) {
                    return true;
                }
                String candidateName = stringOrNull(m.get("name"));
                if (id.equals(candidateName)) {
                    return true;
                }
            } else if (item != null && id.equals(item.toString())) {
                return true;
            }
        }
        return false;
    }

    private static String stringOrNull(Object v) {
        if (!(v instanceof String s) || s.isBlank()) {
            return null;
        }
        return s.strip();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private static List<?> asList(Object value) {
        return value instanceof List<?> l ? l : List.of();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String typeName(Throwable e) {
        return e == null ? "unknown" : e.getClass().getSimpleName();
    }

    private static Map<String, Object> boundedMap(Map<String, Object> src, int depth) {
        Map<String, Object> out = new LinkedHashMap<>();
        int i = 0;
        for (Map.Entry<String, Object> e : src.entrySet()) {
            if (i++ >= MAX_CONTEXT_ITEMS) {
                break;
            }
            out.put(e.getKey(), bounded(e.getValue(), depth + 1));
        }
        return out;
    }

    static Object bounded(Object value, int depth) {
        if (value == null || value instanceof Boolean || value instanceof Number) {
            return value;
        }
        if (value instanceof String s) {
            return s.length() <= MAX_CONTEXT_STR ? s : s.substring(0, MAX_CONTEXT_STR) + "…";
        }
        if (depth >= MAX_CONTEXT_DEPTH) {
            return "<truncated>";
        }
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            int i = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (i++ >= MAX_CONTEXT_ITEMS) {
                    break;
                }
                String key = String.valueOf(e.getKey());
                String low = key.toLowerCase();
                if (low.contains("password") || low.contains("token") || low.contains("secret")
                        || low.contains("authorization") || low.contains("cookie")
                        || low.contains("api_key") || low.contains("apikey")
                        || low.contains("credential") || low.contains("prompt")
                        || low.contains("response")) {
                    continue;
                }
                out.put(key, bounded(e.getValue(), depth + 1));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < Math.min(list.size(), MAX_CONTEXT_ITEMS); i++) {
                out.add(bounded(list.get(i), depth + 1));
            }
            return out;
        }
        String text = String.valueOf(value);
        return text.length() <= MAX_CONTEXT_STR ? text : text.substring(0, MAX_CONTEXT_STR) + "…";
    }

    static final class ContextRequest {
        Long planId;
        String incidentNo;
        Long runId;
        String orderSn;
    }

    private static final class ContextSnapshot {
        final Map<String, Object> requested = new LinkedHashMap<>();
        final List<Map<String, Object>> evidence = new ArrayList<>();
        Map<String, Object> snapshot = new LinkedHashMap<>();
    }

    static final class ContextError extends RuntimeException {
        final long code;

        ContextError(long code, String message) {
            super(message);
            this.code = code;
        }
    }
}
