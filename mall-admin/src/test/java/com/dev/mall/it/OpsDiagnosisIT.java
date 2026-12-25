package com.dev.mall.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 诊断触发与多 Agent 运行视图的运行时行为集成测试。
 *
 * <p>覆盖点：
 * <ol>
 *   <li>POST 触发诊断：返回 202 受理、状态 QUEUED，并写入审计行（审计 actor 取自 Sa-Token 登录身份，不信任请求参数）；同一事件重复触发返回已有 run_id（去重）；</li>
 *   <li>并发触发同一事件：靠 `active_incident` 唯一键兜底——两个请求拿到同一 run_id，库里恰一行、审计恰一行；</li>
 *   <li>GET 详情：回显 status 名 + hypotheses/step_trace 字段 + agents 概要；</li>
 *   <li>`/agents` 视图在读取时组装：role/objective/status/tool_calls/evidence_ids/duration_ms/parent_task_id 逐项来自事件流；</li>
 *   <li>`/messages` 视图在读取时组装：handoff 事件映射为 dispatch、agent.message 原样透传，按 seq 排序并支持分页；</li>
 *   <li>`/cancel` 各分支：run 不存在 404 / 已终态 409 / 进行中转 CANCELLING / 未被领取的 QUEUED 直接收敛为 CANCELLED / 重复取消幂等 / 状态与租约矛盾的畸形数据返回 409 冲突；</li>
 *   <li>控制器开关声明在位：OpsDiagnosisController 必须挂 `mall.ops.enabled` 的 @ConditionalOnProperty。</li>
 * </ol>
 *
 * <p>夹具统一使用 997_4xx 保留号段（与 `OpsTraceTimelineIT` 相同）；`@AfterEach` 删除四张表的夹具数据并断言回读为零。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-m5e-diagnosis-placeholder-not-a-secret",
        // 与 ActionRegistryIT 一致：开启 ops 功能就必须配置修复预检密钥，缺失时启动直接失败（fail-loud）。
        "mall.ops.repair.precheck-secret=it-m7b2b-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // /ops/** 接口都在 admin 登录守卫内，业务请求必须带登录态
class OpsDiagnosisIT {

    private static final long INCIDENT_ID = 997_401L;
    /** 无需真实存在的事件：相关表只要求 incident_id 非空，用 997_4xx 保留号段自造即可 */
    private static final String INCIDENT_NO = "INC-ITM5E-0001";
    private static final String ACTOR = "admin:" + AdminItAuthSeam.IT_ADMIN_ID;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
    }

    /**
     * 夹具库需要存储过程 `ops_request_cancel`（表结构在 `upgrade-ops-tables.sql`，过程定义在 `upgrade-ops-user.sql`）。
     * 该脚本不能整份执行：含 `DELIMITER` 块，且口令占位符未替换时会中止，
     * 因此只从脚本中抽出这一枚 CREATE 语句单独执行；
     * 做法沿用 portal 的 `OpsReconcileIT.ensureAuthProcedure`——验证的是产品脚本里的过程定义本身，不是测试替身。
     */
    @BeforeAll
    static void ensureCancelProcedure() throws Exception {
        AdminItMiddleware.start(); // @BeforeAll 早于 Spring 上下文装配触发 @DynamicPropertySource，这里需显式启动（幂等）
        if (scalar("SELECT COUNT(*) FROM information_schema.routines WHERE routine_schema = DATABASE()"
                + " AND routine_name = 'ops_request_cancel'") > 0) {
            return;
        }
        String sql = StreamUtils.copyToString(
                new FileSystemResource("../document/sql/upgrade-ops-user.sql").getInputStream(),
                StandardCharsets.UTF_8);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?is)CREATE\\s+DEFINER[^\\n]*PROCEDURE[^\\n]*ops_request_cancel.*?\\nEND\\s*\\$\\$")
                .matcher(sql);
        assertThat(m.find()).as("必须在产品脚本里找到 ops_request_cancel 的 CREATE 语句").isTrue();
        // 三处改写：去 DEFINER 子句（夹具库没有 ops_definer 用户）；去 `mall` schema 前缀；语句结束符 `$$` 换回 `;`
        String ddl = m.group()
                .replaceAll("(?is)^CREATE\\s+DEFINER\\s*=\\s*`[^`]+`@`[^`]+`\\s*", "CREATE ")
                .replace("`mall`.", "")
                .replace("mall.", "")
                .replaceAll("(?s)\\$\\$\\s*$", ";");
        execute(ddl);
        assertThat(scalar("SELECT COUNT(*) FROM information_schema.routines WHERE routine_schema = DATABASE()"
                + " AND routine_name = 'ops_request_cancel'")).as("过程必须真的建进夹具库").isGreaterThan(0);
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID))
                .as("ops_diagnosis_run 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE id = " + INCIDENT_ID))
                .as("ops_incident 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID))
                .as("ops_audit_event 残留").isZero();
    }

    private static void removeFixtures() {
        update("DELETE FROM ops_diagnosis_event WHERE run_id IN"
                        + " (SELECT id FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID + ")",
                "DELETE FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID,
                "DELETE FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID,
                "DELETE FROM ops_incident WHERE id = " + INCIDENT_ID);
    }

    private static void seedIncident() {
        update("INSERT INTO ops_incident (id, incident_no, fingerprint, type, severity, status, order_id,"
                + " order_sn, title, detected_at, last_seen_at, detect_count) VALUES (" + INCIDENT_ID + ", '"
                + INCIDENT_NO + "', 'A1:997401:oms_order', 'PAY_ORDER_MISMATCH', 2, 1, 997401, 'IT-M5E-997401',"
                + " 'IT m5e 诊断夹具事件', NOW(), NOW(), 1)");
    }

    private static long seedRun(int status) {
        update("INSERT INTO ops_diagnosis_run (incident_id, status) VALUES (" + INCIDENT_ID + ", " + status + ")");
        return scalar("SELECT MAX(id) FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID);
    }

    private static void seedEvent(long runId, long seq, String type, String agentId, String taskId,
                                  String payload, String createTime) {
        update("INSERT INTO ops_diagnosis_event (run_id, seq, event_type, agent_id, task_id, payload, create_time)"
                + " VALUES (" + runId + ", " + seq + ", '" + type + "', "
                + (agentId == null ? "NULL" : "'" + agentId + "'") + ", "
                + (taskId == null ? "NULL" : "'" + taskId + "'") + ", '"
                + payload.replace("'", "''") + "', '" + createTime + "')");
    }

    // ------------------------------------------------------------------ 触发诊断（建 run 与去重）
    @Test
    @DisplayName("触发诊断：202 受理 + QUEUED 落库 + 审计行（actor=Sa-Token 身份）+ 重复请求返回已有 run_id")
    void diagnoseCreatesQueuedRunWithAuditRowAndDedups() throws Exception {
        seedIncident();

        MvcResult first = mockMvc.perform(post("/ops/incidents/" + INCIDENT_NO + "/diagnose"))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location",
                        org.hamcrest.Matchers.matchesPattern("/ops/diagnoses/\\d+")))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.run_id").isNumber())
                .andExpect(jsonPath("$.data.poll_url").value(
                        org.hamcrest.Matchers.matchesPattern("/ops/diagnoses/\\d+")))
                .andReturn();
        long runId = dataOf(first).get("run_id").asLong();

        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID
                + " AND status = 1")).as("QUEUED run 恰一行").isEqualTo(1);
        // 审计行：actor 只从 Sa-Token 可信上下文取；event_key 唯一、action=CREATE、after_state=QUEUED
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID
                + " AND actor = '" + ACTOR + "' AND action = 'CREATE' AND after_state = 'QUEUED'"
                + " AND event_key = 'run:" + runId + ":CREATE:" + ACTOR + ":trigger'"))
                .as("审计行形状（actor/action/after_state/event_key）").isEqualTo(1);

        // 重复请求（去重）：返回同一 run_id、不新建行、不重复审计
        MvcResult second = mockMvc.perform(post("/ops/incidents/" + INCIDENT_NO + "/diagnose"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.run_id").value((int) runId))
                .andReturn();
        assertThat(dataOf(second).get("run_id").asLong()).as("第二次拿到同一 run").isEqualTo(runId);
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID))
                .as("去重后仍恰一行").isEqualTo(1);
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID))
                .as("去重不重复写审计").isEqualTo(1);
    }

    // ------------------------------------------------------------------ 并发触发兜底
    @Test
    @DisplayName("并发两发：active_incident 兜底 —— 同 run_id、库里恰一行、审计恰一行")
    void concurrentTriggersShareSingleActiveRun() throws Exception {
        seedIncident();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return mockMvc.perform(post("/ops/incidents/" + INCIDENT_NO + "/diagnose")).andReturn();
                }));
            }
            gate.countDown();
            List<Long> runIds = new ArrayList<>();
            for (Future<MvcResult> f : futures) {
                MvcResult r = f.get(15, TimeUnit.SECONDS);
                assertThat(r.getResponse().getStatus()).as("并发发全 202（⛔ 不许把唯一键冲突漏成 500）")
                        .isEqualTo(202);
                runIds.add(dataOf(r).get("run_id").asLong());
            }
            assertThat(runIds.get(0)).as("两发同一 run").isEqualTo(runIds.get(1));
            assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID))
                    .as("库里恰一行").isEqualTo(1);
            assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID))
                    .as("审计恰一行").isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ run 详情
    @Test
    @DisplayName("详情：status 名 + hypotheses/step_trace 回显 + agents 概要（读时组装）")
    void runDetailEchoesContractFields() throws Exception {
        seedIncident();
        long runId = seedRun(3); // DONE
        update("UPDATE ops_diagnosis_run SET hypotheses = '[{\"id\":\"H1\",\"state\":\"supported\"}]',"
                + " diagnosis = '{\"confidence\":0.8}', step_trace = '[{\"agent\":\"order\",\"tool\":\"order_digest\"}]',"
                + " model_version = 'it-m5e-model' WHERE id = " + runId);
        seedEvent(runId, 1, "agent.started", "order", "order-investigation",
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"role\":\"INVESTIGATOR\",\"taskId\":\"order-investigation\"}",
                "2026-01-01 00:00:00");
        seedEvent(runId, 2, "agent.completed", "order", null,
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"status\":\"DONE\",\"summary\":\"核验完成\"}",
                "2026-01-01 00:00:02");

        mockMvc.perform(get("/ops/diagnoses/" + runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.run_id").value((int) runId))
                .andExpect(jsonPath("$.data.status").value("DONE"))
                .andExpect(jsonPath("$.data.hypotheses[0].id").value("H1"))
                .andExpect(jsonPath("$.data.step_trace[0].tool").value("order_digest"))
                .andExpect(jsonPath("$.data.agents_summary[0].agent_id").value("order"))
                .andExpect(jsonPath("$.data.agents_summary[0].status").value("DONE"));
    }

    // ------------------------------------------------------------------ /agents 视图
    @Test
    @DisplayName("/agents 读时组装：role/objective/status/tool_calls/evidence_ids/duration_ms/parent_task_id 全来自事件流")
    void agentsViewAssemblesFromEventStream() throws Exception {
        seedIncident();
        long runId = seedRun(3);
        seedEvent(runId, 1, "agent.started", "order", "order-investigation",
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"role\":\"INVESTIGATOR\",\"taskId\":\"order-investigation\"}",
                "2026-01-01 00:00:00");
        seedEvent(runId, 2, "agent.handoff", null, "order-investigation",
                "{\"runId\":" + runId + ",\"from\":\"coordinator\",\"to\":\"order\",\"taskId\":\"order-investigation\","
                        + "\"objective\":\"核验订单状态与历史\"}", "2026-01-01 00:00:00");
        seedEvent(runId, 3, "tool.completed", "order", null,
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"tool\":\"order_digest\",\"digest\":\"…\",\"ms\":150}",
                "2026-01-01 00:00:01");
        seedEvent(runId, 4, "tool.completed", "order", null,
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"tool\":\"active_pay_query\",\"digest\":\"…\",\"ms\":90}",
                "2026-01-01 00:00:01");
        seedEvent(runId, 5, "evidence.added", "order", null,
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"evidenceId\":21,\"sourceType\":\"OMS_ORDER\","
                        + "\"summary\":\"订单状态\",\"trustLevel\":\"HIGH\"}", "2026-01-01 00:00:01");
        seedEvent(runId, 6, "evidence.added", "order", null,
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"evidenceId\":22,\"sourceType\":\"PAY_QUERY\","
                        + "\"summary\":\"通道回执\",\"trustLevel\":\"HIGH\"}", "2026-01-01 00:00:01");
        seedEvent(runId, 7, "agent.completed", "order", null,
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"status\":\"DONE\",\"summary\":\"核验完成\"}",
                "2026-01-01 00:00:02");
        seedEvent(runId, 8, "agent.started", "payment", "payment-investigation",
                "{\"runId\":" + runId + ",\"agentId\":\"payment\",\"role\":\"INVESTIGATOR\",\"taskId\":\"payment-investigation\"}",
                "2026-01-01 00:00:00");
        seedEvent(runId, 9, "agent.failed", "payment", null,
                "{\"runId\":" + runId + ",\"agentId\":\"payment\",\"error\":\"工具超时\"}",
                "2026-01-01 00:00:03");

        mockMvc.perform(get("/ops/diagnoses/" + runId + "/agents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].agent_id").value("order"))
                .andExpect(jsonPath("$.data[0].role").value("INVESTIGATOR"))
                .andExpect(jsonPath("$.data[0].domain").value("order"))
                .andExpect(jsonPath("$.data[0].status").value("DONE"))
                .andExpect(jsonPath("$.data[0].objective").value("核验订单状态与历史"))
                .andExpect(jsonPath("$.data[0].tool_calls").value(2))
                .andExpect(jsonPath("$.data[0].evidence_ids[0]").value(21))
                .andExpect(jsonPath("$.data[0].evidence_ids[1]").value(22))
                .andExpect(jsonPath("$.data[0].parent_task_id").value("order-investigation"))
                .andExpect(jsonPath("$.data[0].duration_ms").value(2000))
                .andExpect(jsonPath("$.data[0].started_at").exists())
                .andExpect(jsonPath("$.data[0].finished_at").exists())
                .andExpect(jsonPath("$.data[0].tokens").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data[1].agent_id").value("payment"))
                .andExpect(jsonPath("$.data[1].status").value("FAILED"))
                .andExpect(jsonPath("$.data[1].tokens").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    @DisplayName("/agents tokens：从 llm.completed 按 agentId 累加 totalTokens；无事件/无 usage 保持 null")
    void agentsTokensAggregateFromLlmCompleted() throws Exception {
        seedIncident();
        long runId = seedRun(3);
        seedEvent(runId, 1, "agent.started", "order", "order-investigation",
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"role\":\"INVESTIGATOR\","
                        + "\"taskId\":\"order-investigation\"}", "2026-01-01 00:00:00");
        seedEvent(runId, 2, "llm.completed", "order", null,
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"role\":\"INVESTIGATOR\","
                        + "\"stage\":\"investigate\",\"model\":\"m\",\"promptTokens\":60,"
                        + "\"completionTokens\":40,\"totalTokens\":100,\"latencyMs\":120,"
                        + "\"finishReason\":\"stop\"}", "2026-01-01 00:00:01");
        seedEvent(runId, 3, "llm.completed", "order", null,
                "{\"runId\":" + runId + ",\"agentId\":\"order\",\"role\":\"INVESTIGATOR\","
                        + "\"stage\":\"followup\",\"model\":\"m\",\"promptTokens\":20,"
                        + "\"completionTokens\":30,\"totalTokens\":50,\"latencyMs\":80,"
                        + "\"finishReason\":\"stop\"}", "2026-01-01 00:00:02");
        seedEvent(runId, 4, "agent.started", "payment", "payment-investigation",
                "{\"runId\":" + runId + ",\"agentId\":\"payment\",\"role\":\"INVESTIGATOR\","
                        + "\"taskId\":\"payment-investigation\"}", "2026-01-01 00:00:00");
        seedEvent(runId, 5, "llm.completed", "payment", null,
                "{\"runId\":" + runId + ",\"agentId\":\"payment\",\"role\":\"INVESTIGATOR\","
                        + "\"stage\":\"investigate\",\"model\":\"m\",\"promptTokens\":null,"
                        + "\"completionTokens\":null,\"totalTokens\":null,\"latencyMs\":30,"
                        + "\"finishReason\":\"error\"}", "2026-01-01 00:00:03");
        seedEvent(runId, 6, "agent.started", "stock", "stock-investigation",
                "{\"runId\":" + runId + ",\"agentId\":\"stock\",\"role\":\"INVESTIGATOR\","
                        + "\"taskId\":\"stock-investigation\"}", "2026-01-01 00:00:00");

        mockMvc.perform(get("/ops/diagnoses/" + runId + "/agents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0].agent_id").value("order"))
                .andExpect(jsonPath("$.data[0].tokens").value(150))
                .andExpect(jsonPath("$.data[1].agent_id").value("payment"))
                .andExpect(jsonPath("$.data[1].tokens").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data[2].agent_id").value("stock"))
                .andExpect(jsonPath("$.data[2].tokens").value(org.hamcrest.Matchers.nullValue()));
    }

    // ------------------------------------------------------------------ /messages 视图
    @Test
    @DisplayName("/messages 读时组装 + 分页：handoff→dispatch、agent.message 原样、seq 升序、CommonPage 形状")
    void messagesViewAssemblesAndPaginates() throws Exception {
        seedIncident();
        long runId = seedRun(2);
        seedEvent(runId, 1, "agent.handoff", null, "order-investigation",
                "{\"runId\":" + runId + ",\"from\":\"coordinator\",\"to\":\"order\",\"taskId\":\"order-investigation\","
                        + "\"objective\":\"核验订单状态\"}", "2026-01-01 00:00:00");
        seedEvent(runId, 2, "agent.message", null, "order-investigation",
                "{\"runId\":" + runId + ",\"from\":\"order\",\"to\":\"coordinator\",\"taskId\":\"order-investigation\","
                        + "\"kind\":\"result\",\"summary\":\"完成：findings=2\"}", "2026-01-01 00:00:01");
        seedEvent(runId, 3, "agent.message", null, "payment-investigation",
                "{\"runId\":" + runId + ",\"from\":\"payment\",\"to\":\"coordinator\",\"taskId\":\"payment-investigation\","
                        + "\"kind\":\"note\",\"summary\":\"失败：工具超时\"}", "2026-01-01 00:00:02");

        mockMvc.perform(get("/ops/diagnoses/" + runId + "/messages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(3))
                .andExpect(jsonPath("$.data.list.length()").value(3))
                .andExpect(jsonPath("$.data.list[0].kind").value("dispatch"))
                .andExpect(jsonPath("$.data.list[0].from").value("coordinator"))
                .andExpect(jsonPath("$.data.list[0].to").value("order"))
                .andExpect(jsonPath("$.data.list[0].seq").value(1))
                .andExpect(jsonPath("$.data.list[0].summary").value("核验订单状态"))
                .andExpect(jsonPath("$.data.list[0].ts").exists())
                .andExpect(jsonPath("$.data.list[1].kind").value("result"))
                .andExpect(jsonPath("$.data.list[2].kind").value("note"));

        // 分页：第二页只剩 1 条（且仍是 seq 序的尾巴）
        mockMvc.perform(get("/ops/diagnoses/" + runId + "/messages").param("pageNum", "2").param("pageSize", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(3))
                .andExpect(jsonPath("$.data.list.length()").value(1))
                .andExpect(jsonPath("$.data.list[0].seq").value(3));
    }

    // ------------------------------------------------------------------ 取消状态机

    @Test
    @DisplayName("取消①：查无 ⇒ 404 OPS_RUN_NOT_FOUND（过程 NO_SUCH_RUN 分支）")
    void cancelUnknownRunIs404() throws Exception {
        mockMvc.perform(post("/ops/diagnoses/999999999/cancel"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("OPS_RUN_NOT_FOUND")));
    }

    @Test
    @DisplayName("取消②：已终态 ⇒ 409 OPS_RUN_NOT_CANCELLABLE，状态/事件/审计零变化")
    void cancelTerminalRunIs409WithoutWrites() throws Exception {
        seedIncident();
        long doneRun = seedRun(3);

        mockMvc.perform(post("/ops/diagnoses/" + doneRun + "/cancel"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("OPS_RUN_NOT_CANCELLABLE")));

        assertThat(scalar("SELECT status FROM ops_diagnosis_run WHERE id = " + doneRun)).isEqualTo(3);
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_event WHERE run_id = " + doneRun))
                .as("终态拒绝不得写事件").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID))
                .as("终态拒绝不得写审计").isZero();
    }

    @Test
    @DisplayName("取消③：RUNNING ⇒ 202 + CANCELLING，状态落 6 + run_cancelling 事件 + CANCEL 审计（actor=会话身份）")
    void cancelRunningRunRequestsCancelling() throws Exception {
        seedIncident();
        long run = seedRun(2);
        update("UPDATE ops_diagnosis_run SET worker_owner = 'svc:it-worker',"
                + " lease_until = NOW() + INTERVAL 5 MINUTE, heartbeat_at = NOW() WHERE id = " + run);

        mockMvc.perform(post("/ops/diagnoses/" + run + "/cancel"))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/ops/diagnoses/" + run))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.run_id").value((int) run))
                .andExpect(jsonPath("$.data.status").value("CANCELLING"));

        assertThat(scalar("SELECT status FROM ops_diagnosis_run WHERE id = " + run)).isEqualTo(6);
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_event WHERE run_id = " + run
                + " AND event_type = 'run_cancelling' AND agent_id = '" + ACTOR + "'"))
                .as("事件 actor 只从会话取").isEqualTo(1);
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID
                + " AND action = 'CANCEL' AND actor = '" + ACTOR + "'"
                + " AND before_state = '2' AND after_state = '6'"))
                .as("CANCEL 审计 2→6、署名是会话身份").isEqualTo(1);
    }

    @Test
    @DisplayName("取消④：QUEUED 未被领取 ⇒ 202 + CANCELLED，6/7 同事务收敛（⛔ 留死档）")
    void cancelUnclaimedQueuedRunConvergesToCancelled() throws Exception {
        seedIncident();
        long run = seedRun(1);

        mockMvc.perform(post("/ops/diagnoses/" + run + "/cancel"))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/ops/diagnoses/" + run))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));

        assertThat(scalar("SELECT status FROM ops_diagnosis_run WHERE id = " + run))
                .as("无人领取 ⇒ 当场收敛到 CANCELLED(7)").isEqualTo(7);
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_run WHERE id = " + run
                + " AND finished_at IS NOT NULL")).as("终态时间要落").isEqualTo(1);
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_event WHERE run_id = " + run
                + " AND event_type IN ('run_cancelling', 'run_cancelled')"))
                .as("run_cancelling + run_cancelled 两条事件").isEqualTo(2);
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID
                + " AND action = 'CANCEL' AND before_state = '1' AND after_state = '7'"))
                .as("CANCEL 审计 1→7").isEqualTo(1);
    }

    @Test
    @DisplayName("取消⑤：CANCELLING 重放 ⇒ 202 幂等，零新事件/零新审计")
    void cancelAlreadyCancellingIsIdempotent() throws Exception {
        seedIncident();
        long run = seedRun(6);

        mockMvc.perform(post("/ops/diagnoses/" + run + "/cancel"))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/ops/diagnoses/" + run))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value("CANCELLING"));

        assertThat(scalar("SELECT status FROM ops_diagnosis_run WHERE id = " + run)).isEqualTo(6);
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_event WHERE run_id = " + run))
                .as("重复取消不产生第二条事件").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID))
                .as("重复取消不产生第二条审计").isZero();
    }

    @Test
    @DisplayName("取消⑥：QUEUED 却已带 owner/租约（畸形）⇒ 409 OPS_RUN_CANCEL_CONFLICT，零写入")
    void cancelQueuedWithOwnerIsConflict() throws Exception {
        seedIncident();
        long run = seedRun(1);
        update("UPDATE ops_diagnosis_run SET worker_owner = 'svc:it-worker',"
                + " lease_until = NOW() + INTERVAL 5 MINUTE WHERE id = " + run);

        mockMvc.perform(post("/ops/diagnoses/" + run + "/cancel"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("OPS_RUN_CANCEL_CONFLICT")));

        assertThat(scalar("SELECT status FROM ops_diagnosis_run WHERE id = " + run))
                .as("冲突分支零写").isEqualTo(1);
        assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_event WHERE run_id = " + run)).isZero();
    }

    // ------------------------------------------------------------------ 控制器开关声明
    @Test
    @DisplayName("门控声明在位：OpsDiagnosisController 必须挂 mall.ops.enabled=true 的 @ConditionalOnProperty")
    void controllerGateAnnotationDeclaresOpsEnabled() throws Exception {
        Class<?> controller = Class.forName("com.dev.mall.admin.ops.diagnosis.OpsDiagnosisController");
        org.springframework.boot.autoconfigure.condition.ConditionalOnProperty gate =
                controller.getAnnotation(org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class);
        assertThat(gate).as("整类门控注解在位（门控关闭 ⇒ 路由不注册 = 404 语义）").isNotNull();
        assertThat(gate.name()).containsExactly("mall.ops.enabled");
        assertThat(gate.havingValue()).isEqualTo("true");
    }

    // ------------------------------------------------------------------ 受理诊断对 incident 状态的影响
    @Test
    @DisplayName("受理诊断 ⇒ incident OPEN(1)→IN_PROGRESS(2)（03 §4.1「系统·建 run 时」）")
    void diagnoseAdvancesIncidentFromOpenToInProgress() throws Exception {
        seedIncident();
        assertThat(scalar("SELECT status FROM ops_incident WHERE id = " + INCIDENT_ID))
                .as("前置：夹具是 OPEN(1)").isEqualTo(1);

        mockMvc.perform(post("/ops/incidents/" + INCIDENT_NO + "/diagnose"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("QUEUED"));

        assertThat(scalar("SELECT status FROM ops_incident WHERE id = " + INCIDENT_ID))
                .as("🔴 受理诊断 ⇒ incident 1→2（消掉工装代填；precheck 要求 ∈{2,3} 才过得去）").isEqualTo(2);
        assertThat(scalar("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + INCIDENT_ID))
                .as("审计仍恰一行：§4.1 该行 原子性=否、不要求单独审计行").isEqualTo(1);
    }

    @Test
    @DisplayName("负向：incident 已 IN_PROGRESS(2) 或终态 ⇒ 受理诊断⛔ 不改状态（条件更新只从 OPEN 推）")
    void diagnoseDoesNotMoveNonOpenIncident() throws Exception {
        // (a) 已 IN_PROGRESS(2)：条件更新命中 0 行
        seedIncident();
        update("UPDATE ops_incident SET status = 2 WHERE id = " + INCIDENT_ID);
        mockMvc.perform(post("/ops/incidents/" + INCIDENT_NO + "/diagnose")).andExpect(status().isAccepted());
        assertThat(scalar("SELECT status FROM ops_incident WHERE id = " + INCIDENT_ID))
                .as("已 IN_PROGRESS ⇒ 保持 2（⛔ 不回退、不重复推）").isEqualTo(2);

        // (b) 终态 RESOLVED(4) 被误触发：不得被改回 2。重造夹具是为了走「建 run」路径而不是去重早返回
        removeFixtures();
        seedIncident();
        update("UPDATE ops_incident SET status = 4, resolved_at = NOW() WHERE id = " + INCIDENT_ID);
        mockMvc.perform(post("/ops/incidents/" + INCIDENT_NO + "/diagnose")).andExpect(status().isAccepted());
        assertThat(scalar("SELECT status FROM ops_incident WHERE id = " + INCIDENT_ID))
                .as("终态 RESOLVED(4) ⛔ 不被覆盖成 2").isEqualTo(4);
    }

    @Test
    @DisplayName("建 run 审计失败 ⇒ 500/WRITE_FAILED，run 0 行、incident 仍 OPEN（半截提交回归）")
    void auditFailureLeavesNoRun() throws Exception {
        seedIncident();
        ItSql.executeAsRoot("DROP TRIGGER IF EXISTS chk_it_diag",
                "CREATE TRIGGER chk_it_diag BEFORE INSERT ON ops_audit_event"
                        + " FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'chk_it_diag'");
        try {
            mockMvc.perform(post("/ops/incidents/" + INCIDENT_NO + "/diagnose"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value(500))
                    .andExpect(jsonPath("$.message").value("WRITE_FAILED"));
            assertThat(scalar("SELECT COUNT(*) FROM ops_diagnosis_run WHERE incident_id = " + INCIDENT_ID))
                    .as("写审计失败 ⇒ 运行行必须回滚").isZero();
            assertThat(scalar("SELECT status FROM ops_incident WHERE id = " + INCIDENT_ID))
                    .as("审计失败 ⇒ incident 不得推进到 IN_PROGRESS").isEqualTo(1);
        } finally {
            ItSql.executeAsRoot("DROP TRIGGER IF EXISTS chk_it_diag");
        }
    }

    // ------------------------------------------------------------------ helpers
    private static JsonNode dataOf(MvcResult result) throws Exception {
        JsonNode root = MAPPER.readTree(result.getResponse().getContentAsString());
        return root.get("data");
    }

    /** 执行单条 DDL。过程体里自带分号，不能走 {@code update(String...)} 那种逐条 executeUpdate 的方式 */
    private static void execute(String sql) {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        } catch (Exception e) {
            throw new IllegalStateException("夹具 DDL 失败: " + e.getMessage(), e);
        }
    }

    private static void update(String... sqls) {
        ItSql.update(sqls);
    }

    private static long scalar(String sql) {
        return ItSql.scalarLongOrMinusOne(sql);
    }
}
