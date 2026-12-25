package com.dev.mall.it;

import com.dev.mall.admin.shared.client.MallAiOpsClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 阶段 11 X-P2 只读运维助手代理接口集成测试。
 *
 * <p>覆盖：登录态与内部代理转发、上下文（计划/事件/诊断运行）服务端存在性与归属校验、
 * 缺失/不匹配/类型错错码、选项与模型缺失降级、建议动作注册表过滤、证据由服务端构造、
 * mall-ai 异常/限流固定降级且不泄漏上游原文、不写审计表。
 *
 * <p>夹具号段 994_7xx（事件）/994_8xx（计划）/994_9xx（诊断运行），避开既有 990~994_2xx~6xx。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-x2-placeholder-not-a-secret",
        "mall.ops.repair.precheck-secret=it-x2-precheck-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(OpsApprovalChallengeIT.OpsApprovalAuthSeam.class)
class OpsAssistantProxyIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final long INCIDENT_A = 994_701L;
    private static final long INCIDENT_B = 994_702L;
    private static final long PLAN_A = 994_801L;
    private static final long PLAN_B = 994_802L;
    private static final long RUN_A = 994_901L;
    private static final String INCIDENT_A_NO = "INC-IT-ASSIST-994701";
    private static final String INCIDENT_B_NO = "INC-IT-ASSIST-994702";

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private MallAiOpsClient aiClient;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
    }

    @BeforeEach
    void fixtures() throws Exception {
        removeFixtures();
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO ops_incident (id, incident_no, fingerprint, type, severity, status, order_id,"
                    + " order_sn, title, detected_at, last_seen_at, detect_count, source) VALUES ("
                    + INCIDENT_A + ", '" + INCIDENT_A_NO + "', 'A:" + INCIDENT_A + ":oms_order', "
                    + "'PAY_ORDER_MISMATCH', 2, 2, 994761, 'ASSIST-IT-761', 'IT assistant 计划事件',"
                    + " NOW(), NOW(), 1, 1)");
            s.execute("INSERT INTO ops_incident (id, incident_no, fingerprint, type, severity, status, order_id,"
                    + " order_sn, title, detected_at, last_seen_at, detect_count, source) VALUES ("
                    + INCIDENT_B + ", '" + INCIDENT_B_NO + "', 'B:" + INCIDENT_B + ":oms_order', "
                    + "'REFUND_MISMATCH', 3, 2, 994762, 'ASSIST-IT-762', 'IT assistant 另一个事件',"
                    + " NOW(), NOW(), 1, 1)");
            s.execute("INSERT INTO ops_repair_plan (id, incident_id, version, action, preconditions, params,"
                    + " risk_level, status, created_by) VALUES (" + PLAN_A + ", " + INCIDENT_A
                    + ", 1, 'reconcile_order_payment', JSON_ARRAY(), "
                    + "JSON_OBJECT('order_id', 994761, 'order_sn', 'ASSIST-IT-761', 'amount', 199.00, 'currency', 'CNY'),"
                    + " 2, 3, 'agent')");
            s.execute("INSERT INTO ops_repair_plan (id, incident_id, version, action, preconditions, params,"
                    + " risk_level, status, created_by) VALUES (" + PLAN_B + ", " + INCIDENT_B
                    + ", 1, 'reconcile_order_payment', JSON_ARRAY(), "
                    + "JSON_OBJECT('order_id', 994762, 'order_sn', 'ASSIST-IT-762', 'amount', 199.00, 'currency', 'CNY'),"
                    + " 2, 3, 'agent')");
            s.execute("INSERT INTO ops_diagnosis_run (id, incident_id, status, create_time, model_version)"
                    + " VALUES (" + RUN_A + ", " + INCIDENT_A + ", 1, NOW(), 'test-model')");
            s.execute("INSERT INTO ops_audit_event (incident_id, actor, action, detail, event_key, create_time)"
                    + " VALUES (" + INCIDENT_A + ", 'agent', 'CREATE', JSON_OBJECT('plan_id', " + PLAN_A
                    + "), 'assistant-it-plan-" + PLAN_A + "-create', '2026-12-17 10:00:00')");
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        removeFixtures();
    }

    private void removeFixtures() throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute("DELETE FROM ops_diagnosis_event WHERE run_id = " + RUN_A);
            s.execute("DELETE FROM ops_audit_event WHERE incident_id IN (" + INCIDENT_A + "," + INCIDENT_B + ")");
            s.execute("DELETE FROM ops_diagnosis_run WHERE id = " + RUN_A);
            s.execute("DELETE FROM ops_repair_plan WHERE id IN (" + PLAN_A + "," + PLAN_B + ")");
            s.execute("DELETE FROM ops_incident WHERE id IN (" + INCIDENT_A + "," + INCIDENT_B + ")");
            try (ResultSet rs = s.executeQuery("SELECT (SELECT COUNT(*) FROM ops_incident WHERE id IN ("
                    + INCIDENT_A + "," + INCIDENT_B + ")) + (SELECT COUNT(*) FROM ops_repair_plan WHERE id IN ("
                    + PLAN_A + "," + PLAN_B + ")) + (SELECT COUNT(*) FROM ops_diagnosis_run WHERE id = " + RUN_A
                    + ")")) {
                assertThat(rs.next() && rs.getLong(1) == 0L).as("X2 夹具残留必须为 0").isTrue();
            }
        }
    }

    // ------------------------------------------------------------------
    // stubs
    // ------------------------------------------------------------------

    private static MallAiOpsClient.AiResponse ai(int status, String json) throws Exception {
        return new MallAiOpsClient.AiResponse(status, Map.of(), MAPPER.readTree(json));
    }

    private static String optionsJson(boolean available) {
        if (!available) {
            return "{\"code\":200,\"message\":\"success\",\"data\":{\"available\":false,"
                    + "\"reason\":\"LLM_NOT_CONFIGURED\",\"agents\":[{\"id\":\"sre-readonly\","
                    + "\"name\":\"只读运维助手\",\"read_only\":true}],\"models\":[],"
                    + "\"default_agent\":\"sre-readonly\",\"default_model\":null}}";
        }
        return "{\"code\":200,\"message\":\"success\",\"data\":{\"available\":true,\"reason\":null,"
                + "\"agents\":[{\"id\":\"sre-readonly\",\"name\":\"只读运维助手\",\"read_only\":true}],"
                + "\"models\":[{\"id\":\"test-model\",\"label\":\"test-model\"}],"
                + "\"default_agent\":\"sre-readonly\",\"default_model\":\"test-model\"}}";
    }

    private static String chatSuccessJson() {
        return "{\"code\":200,\"message\":\"success\",\"data\":{\"reply\":\"计划在预检阶段；请先核对订单支付事实。\","
                + "\"reply_truncated\":false,\"suggested_steps\":["
                + "{\"label\":\"查看计划详情\",\"read_only\":true},"
                + "{\"label\":\"直接执行修复\",\"action\":\"approve_repair_plan\",\"read_only\":true},"
                + "{\"label\":\"对账支付事实\",\"action\":\"reconcile_order_payment\",\"read_only\":true}],"
                + "\"agent\":\"sre-readonly\",\"model\":\"test-model\",\"degraded\":false,"
                + "\"error_code\":null}}";
    }

    private void stubOptionsOk() throws Exception {
        when(aiClient.assistantOptions(anyString())).thenReturn(ai(200, optionsJson(true)));
    }

    private MvcResult postChat(String body) throws Exception {
        return mockMvc.perform(post("/ops/assistant/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    // ------------------------------------------------------------------
    // options
    // ------------------------------------------------------------------

    @Test
    @DisplayName("选项代理：真实回读配置；mall-ai 不可达时返回 available=false 且不编造模型")
    void optionsProxyAndFallback() throws Exception {
        stubOptionsOk();
        mockMvc.perform(get("/ops/assistant/options"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.available").value(true))
                .andExpect(jsonPath("$.data.default_agent").value("sre-readonly"))
                .andExpect(jsonPath("$.data.default_model").value("test-model"))
                .andExpect(jsonPath("$.data.models[0].id").value("test-model"));

        when(aiClient.assistantOptions(anyString())).thenThrow(new IOException("mall-ai secret down"));
        mockMvc.perform(get("/ops/assistant/options"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.available").value(false))
                .andExpect(jsonPath("$.data.reason").value("ASSISTANT_UNAVAILABLE"))
                .andExpect(jsonPath("$.data.models").isEmpty())
                .andExpect(jsonPath("$.data.default_model").isEmpty());
    }

    // ------------------------------------------------------------------
    // 成功路径
    // ------------------------------------------------------------------

    @Test
    @DisplayName("问答成功：上下文校验裁剪、服务端证据、注册动作过滤、不写审计表")
    void chatResolvesContextBuildsEvidenceAndFiltersSteps() throws Exception {
        stubOptionsOk();
        when(aiClient.assistantChat(anyString(), anyMap())).thenReturn(ai(200, chatSuccessJson()));
        long auditBefore = auditCount();

        MvcResult result = mockMvc.perform(post("/ops/assistant/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"为什么计划卡住？\",\"context\":{\"plan_id\":" + PLAN_A
                                + ",\"incident_no\":\"" + INCIDENT_A_NO + "\",\"operator\":\"attacker\","
                                + "\"token\":\"should-not-reach-ai\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.reply").value("计划在预检阶段；请先核对订单支付事实。"))
                .andExpect(jsonPath("$.data.degraded").value(false))
                .andExpect(jsonPath("$.data.error_code").isEmpty())
                .andExpect(jsonPath("$.data.agent").value("sre-readonly"))
                .andExpect(jsonPath("$.data.model").value("test-model"))
                .andExpect(jsonPath("$.data.context.plan_id").value(PLAN_A))
                .andExpect(jsonPath("$.data.context.incident_no").value(INCIDENT_A_NO))
                .andExpect(jsonPath("$.data.evidence[0].type").value("plan"))
                .andExpect(jsonPath("$.data.evidence[0].id").value(String.valueOf(PLAN_A)))
                .andReturn();

        Map<?, ?> body = MAPPER.readValue(result.getResponse().getContentAsString(StandardCharsets.UTF_8), Map.class);
        List<?> steps = (List<?>) ((Map<?, ?>) body.get("data")).get("suggested_steps");
        assertThat(steps).hasSize(2);
        assertThat(((Map<?, ?>) steps.get(0)).get("label")).isEqualTo("查看计划详情");
        assertThat(((Map<?, ?>) steps.get(1)).get("label")).isEqualTo("对账支付事实");
        assertThat(((Map<?, ?>) steps.get(1)).get("action")).isEqualTo("reconcile_order_payment");
        List<?> evidence = (List<?>) ((Map<?, ?>) body.get("data")).get("evidence");
        List<String> types = evidence.stream().map(e -> String.valueOf(((Map<?, ?>) e).get("type"))).toList();
        assertThat(types).contains("plan", "incident");
        assertThat(evidence.stream().map(e -> String.valueOf(((Map<?, ?>) e).get("ref"))))
                .noneMatch(url -> url.contains("attacker") || url.contains("token"));

        ArgumentCaptor<Map<String, Object>> payloadCap = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<String> actorCap = ArgumentCaptor.forClass(String.class);
        verify(aiClient).assistantChat(actorCap.capture(), payloadCap.capture());
        assertThat(actorCap.getValue()).startsWith("admin:");
        Map<String, Object> payload = payloadCap.getValue();
        assertThat(payload)
                .containsEntry("message", "为什么计划卡住？")
                .containsEntry("agent", "sre-readonly")
                .containsEntry("model", "test-model");
        Map<?, ?> sentContext = (Map<?, ?>) payload.get("context");
        List<String> sentKeys = sentContext.keySet().stream().map(String::valueOf).toList();
        assertThat(sentKeys).contains("plan", "incident");
        assertThat(sentContext.toString()).doesNotContain("should-not-reach-ai");
        Map<?, ?> sentPlan = (Map<?, ?>) sentContext.get("plan");
        assertThat(String.valueOf(sentPlan.get("action"))).isEqualTo("reconcile_order_payment");
        assertThat(String.valueOf(sentPlan.get("domain"))).isEqualTo("A");
        List<String> allowedNames = ((List<?>) payload.get("allowed_actions")).stream()
                .map(String::valueOf).toList();
        assertThat(allowedNames).contains("reconcile_order_payment")
                .doesNotContain("approve_repair_plan");
        assertThat(auditCount()).isEqualTo(auditBefore);
    }

    // ------------------------------------------------------------------
    // 参数与上下文校验
    // ------------------------------------------------------------------

    @Test
    @DisplayName("参数校验：message/context/选择非法回 400，且不调用问答上游")
    void invalidRequestInputsReturn400WithoutChatCall() throws Exception {
        stubOptionsOk();

        mockMvc.perform(post("/ops/assistant/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ASSISTANT_MESSAGE_INVALID")));

        mockMvc.perform(post("/ops/assistant/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"q\",\"context\":[\"bad\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ASSISTANT_CONTEXT_INVALID")));

        mockMvc.perform(post("/ops/assistant/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"q\",\"context\":{\"plan_id\":\"994801\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ASSISTANT_CONTEXT_INVALID")));

        mockMvc.perform(post("/ops/assistant/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"q\",\"agent\":\"minimax\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ASSISTANT_SELECTION_INVALID")));

        mockMvc.perform(post("/ops/assistant/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"q\",\"model\":\"not-configured\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ASSISTANT_SELECTION_INVALID")));

        verify(aiClient, never()).assistantChat(anyString(), anyMap());
    }

    @Test
    @DisplayName("上下文校验：不存在回 404；计划与事件不关联回 409；不调用问答上游")
    void missingAndMismatchedContextReturn4xx() throws Exception {
        stubOptionsOk();

        mockMvc.perform(post("/ops/assistant/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"q\",\"context\":{\"plan_id\":999999}}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ASSISTANT_CONTEXT_NOT_FOUND")));

        mockMvc.perform(post("/ops/assistant/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"q\",\"context\":{\"incident_no\":\"NO-SUCH-INC\"}}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ASSISTANT_CONTEXT_NOT_FOUND")));

        mockMvc.perform(post("/ops/assistant/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"q\",\"context\":{\"run_id\":999999}}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ASSISTANT_CONTEXT_NOT_FOUND")));

        mockMvc.perform(post("/ops/assistant/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"q\",\"context\":{\"order_sn\":\"NO-SUCH-ORDER-SN\"}}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ASSISTANT_CONTEXT_NOT_FOUND")));

        mockMvc.perform(post("/ops/assistant/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"q\",\"context\":{\"plan_id\":" + PLAN_A
                                + ",\"incident_no\":\"" + INCIDENT_B_NO + "\"}}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ASSISTANT_CONTEXT_MISMATCH")));

        // 有效的诊断运行上下文可单独通过校验并进入问答转发。
        when(aiClient.assistantChat(anyString(), anyMap())).thenReturn(ai(200, chatSuccessJson()));
        MvcResult ok = postChat("{\"message\":\"q\",\"context\":{\"run_id\":" + RUN_A + "}}");
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        verify(aiClient, org.mockito.Mockito.times(1)).assistantChat(anyString(), anyMap());
    }

    // ------------------------------------------------------------------
    // 降级
    // ------------------------------------------------------------------

    @Test
    @DisplayName("模型未配置/上游异常/限流：固定降级体，不泄漏原文，不产生假回答")
    void chatDegradesCleanly() throws Exception {
        when(aiClient.assistantOptions(anyString())).thenReturn(ai(200, optionsJson(false)));
        mockMvc.perform(post("/ops/assistant/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"q\",\"context\":{\"plan_id\":" + PLAN_A + "}}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.data.degraded").value(true))
                .andExpect(jsonPath("$.data.reply").isEmpty())
                .andExpect(jsonPath("$.data.error_code").value("ASSISTANT_UNAVAILABLE"))
                .andExpect(jsonPath("$.data.suggested_steps").isEmpty())
                .andExpect(jsonPath("$.data.evidence[0].type").value("plan"));
        verify(aiClient, never()).assistantChat(anyString(), anyMap());

        stubOptionsOk();
        when(aiClient.assistantChat(anyString(), anyMap()))
                .thenThrow(new IOException("secret upstream body should not leak"));
        MvcResult failed = postChat("{\"message\":\"q\",\"context\":{\"plan_id\":" + PLAN_A + "}}");
        assertThat(failed.getResponse().getStatus()).isEqualTo(503);
        String failedBody = failed.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(failedBody).contains("\"degraded\":true")
                .contains("\"error_code\":\"ASSISTANT_UNAVAILABLE\"")
                .doesNotContain("secret upstream body");

        doReturn(ai(429, "{\"code\":429,\"message\":\"ASSISTANT_RATE_LIMITED\",\"data\":null}"))
                .when(aiClient).assistantChat(anyString(), anyMap());
        mockMvc.perform(post("/ops/assistant/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"q\",\"context\":{\"plan_id\":" + PLAN_A + "}}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(429))
                .andExpect(jsonPath("$.data.degraded").value(true))
                .andExpect(jsonPath("$.data.reply").isEmpty())
                .andExpect(jsonPath("$.data.error_code").value("ASSISTANT_RATE_LIMITED"))
                .andExpect(jsonPath("$.data.suggested_steps").isEmpty());
    }

    private long auditCount() throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id IN ("
                     + INCIDENT_A + "," + INCIDENT_B + ")")) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
