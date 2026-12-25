package com.dev.mall.admin.ops.diagnosis;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisController;
import com.dev.mall.admin.shared.client.PortalAiTicketClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 运行导出接口的业务层单测（不连库）：验证导出包形状、与详情/Agent/消息/事件同源、敏感键过滤与 404。
 */
class OpsDiagnosisExportTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @DisplayName("导出：十块字段齐全、与详情/agents/messages/events 同源、敏感键被剔除、token 计数保留")
    @SuppressWarnings("unchecked")
    void exportBuildsSanitizedPackageFromSharedAssemblers() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        OpsDiagnosisRepository repository = mock(OpsDiagnosisRepository.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(repository.runById(conn, 9L)).thenReturn(runRow());
        when(repository.runExists(conn, 9L)).thenReturn(true);
        List<Map<String, Object>> events = events();
        when(repository.events(conn, 9L)).thenReturn(events);
        when(repository.eventsAll(conn, 9L)).thenReturn(events);
        when(repository.eventsSince(conn, 9L, 0L, 200)).thenReturn(events);

        OpsDiagnosisService service = new OpsDiagnosisService(
                dataSource, repository, mock(PortalAiTicketClient.class), null);

        JsonNode detail = JSON.valueToTree(service.detail(9L).getData());
        JsonNode agents = JSON.valueToTree(service.agents(9L).getData());
        JsonNode messages = JSON.valueToTree(service.messages(9L, 1, 20).getData().getList());
        JsonNode timeline = JSON.valueToTree(service.events(9L, 0L, 200).getData().get("events"));

        CommonResult<Map<String, Object>> result = service.export(9L);
        assertThat(result.getCode()).isEqualTo(200L);
        Map<String, Object> data = result.getData();
        assertThat(data.keySet()).containsExactly(
                "schema_version", "exported_at", "run", "hypotheses", "missing_evidence",
                "diagnosis", "step_trace", "agents", "messages", "events");
        assertThat(data.get("schema_version")).isEqualTo("v1");
        assertThat(Instant.parse((String) data.get("exported_at"))).isNotNull();

        JsonNode export = JSON.valueToTree(data);
        Map<String, Object> run = (Map<String, Object>) data.get("run");
        assertThat(run.get("run_id")).isEqualTo(9L);
        assertThat(run.get("incident_id")).isEqualTo(5L);
        assertThat(run.get("status")).isEqualTo("DONE");
        assertThat(run.get("model_version")).isEqualTo("it-w5-model");
        assertThat(run.get("step_count")).isEqualTo(7);
        assertThat(run.get("duration_ms")).isEqualTo(5000L);
        assertThat(JSON.valueToTree(run.get("run_id")).equals(detail.get("run_id"))).isTrue();
        assertThat(JSON.valueToTree(run.get("status")).equals(detail.get("status"))).isTrue();
        assertThat(JSON.valueToTree(run.get("model_version")).equals(detail.get("model_version"))).isTrue();
        assertThat(JSON.valueToTree(run.get("finished_at")).equals(detail.get("finished_at"))).isTrue();

        assertThat(export.get("hypotheses")).isEqualTo(detail.get("hypotheses"));
        assertThat(export.get("missing_evidence")).isEqualTo(detail.get("missing_evidence"));
        assertThat(export.get("diagnosis")).isEqualTo(detail.get("diagnosis"));
        assertThat(export.get("agents")).isEqualTo(agents);
        assertThat(export.get("messages")).isEqualTo(messages);
        // 事件除被脱敏的敏感键外，其余字段/ts/顺序与 W-P2 事件读口同源
        JsonNode exportEvents = export.get("events");
        assertThat(exportEvents.size()).isEqualTo(7);
        for (int i = 0; i < exportEvents.size(); i++) {
            assertThat(exportEvents.get(i).get("seq")).isEqualTo(timeline.get(i).get("seq"));
            assertThat(exportEvents.get(i).get("event_type")).isEqualTo(timeline.get(i).get("event_type"));
            assertThat(exportEvents.get(i).get("ts")).isEqualTo(timeline.get(i).get("ts"));
        }

        // 敏感键（凭据/原始 prompt/response）全部剔除；token 计数与 digest 保留
        JsonNode stepTrace = export.get("step_trace");
        JsonNode params = stepTrace.get(0).get("params");
        assertThat(params.has("token")).isFalse();
        assertThat(params.has("password")).isFalse();
        assertThat(params.has("secret")).isFalse();
        assertThat(params.has("prompt")).isFalse();
        assertThat(params.has("response")).isFalse();
        assertThat(params.get("note").asText()).isEqualTo("visible");
        assertThat(params.get("order_id").asLong()).isEqualTo(11L);

        JsonNode llmPayload = exportEvents.get(3).get("payload");
        assertThat(llmPayload.has("token")).isFalse();
        assertThat(llmPayload.has("apiKey")).isFalse();
        assertThat(llmPayload.has("prompt")).isFalse();
        assertThat(llmPayload.has("response")).isFalse();
        assertThat(llmPayload.get("promptTokens").asInt()).isEqualTo(10);
        assertThat(llmPayload.get("promptDigest").asText()).isEqualTo("abc123");

        String serialized = JSON.writeValueAsString(data);
        assertThat(serialized)
                .doesNotContain("SENTINEL-TOKEN", "SENTINEL-PASSWORD", "SENTINEL-SECRET",
                        "SENTINEL-APIKEY", "RAW-PROMPT-SENTINEL", "RAW-RESPONSE-SENTINEL");
    }

    @Test
    @DisplayName("不提供 DELETE /ops/diagnoses/{runId}（诊断运行属审计证据）")
    void diagnosisControllerHasNoDeleteMapping() {
        boolean hasDelete = java.util.Arrays.stream(OpsDiagnosisController.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(RequestMapping.class))
                .map(method -> method.getAnnotation(RequestMapping.class))
                .flatMap(mapping -> java.util.Arrays.stream(mapping.method()))
                .anyMatch(method -> method == RequestMethod.DELETE);
        assertThat(hasDelete).as("诊断运行属审计证据，⛔ 新增 DELETE 运行接口").isFalse();
    }

    @Test
    @DisplayName("不存在的 run ⇒ 404 OPS_RUN_NOT_FOUND")
    void unknownRunIs404() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        OpsDiagnosisRepository repository = mock(OpsDiagnosisRepository.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(repository.runById(conn, 999L)).thenReturn(null);

        OpsDiagnosisService service = new OpsDiagnosisService(
                dataSource, repository, mock(PortalAiTicketClient.class), null);
        CommonResult<Map<String, Object>> result = service.export(999L);
        assertThat(result.getCode()).isEqualTo(404L);
        assertThat(result.getMessage()).contains("OPS_RUN_NOT_FOUND");
    }

    private static Map<String, Object> runRow() {
        Map<String, Object> run = new LinkedHashMap<>();
        Timestamp start = Timestamp.valueOf("2026-12-17 10:00:00");
        Timestamp finish = Timestamp.valueOf("2026-12-17 10:00:05");
        run.put("id", 9L);
        run.put("incident_id", 5L);
        run.put("status", 3);
        run.put("hypotheses", "[{\"id\":\"H1\",\"state\":\"supported\"}]");
        run.put("missing_evidence", "[\"channel_query\"]");
        run.put("diagnosis", "{\"confidence\":0.8}");
        run.put("step_trace", "[{\"agent\":\"order\",\"tool\":\"db_readonly:order_snapshot\","
                + "\"params\":{\"order_id\":11,\"token\":\"SENTINEL-TOKEN\","
                + "\"password\":\"SENTINEL-PASSWORD\",\"secret\":\"SENTINEL-SECRET\","
                + "\"apiKey\":\"SENTINEL-APIKEY\",\"prompt\":\"RAW-PROMPT-SENTINEL\","
                + "\"response\":\"RAW-RESPONSE-SENTINEL\",\"note\":\"visible\"}}]");
        run.put("model_version", "it-w5-model");
        run.put("create_time", start);
        run.put("started_at", start);
        run.put("queue_deadline_at", start);
        run.put("deadline_at", finish);
        run.put("convergence_deadline_at", finish);
        run.put("finished_at", finish);
        run.put("terminal_reason", null);
        run.put("snapshot_version", 1);
        run.put("plan_generation_status", "SKIPPED");
        run.put("plan_generation_reason", null);
        run.put("last_event_seq", 7);
        run.put("heartbeat_at", finish);
        run.put("health_reason", null);
        return run;
    }

    private static List<Map<String, Object>> events() {
        List<Map<String, Object>> events = new ArrayList<>();
        events.add(event(1L, "run_queued", null, null,
                "{\"runId\":9}", "2026-12-17 10:00:00"));
        events.add(event(2L, "agent.started", "order", "order-investigation",
                "{\"agentId\":\"order\",\"role\":\"INVESTIGATOR\",\"taskId\":\"order-investigation\"}",
                "2026-12-17 10:00:01"));
        events.add(event(3L, "agent.handoff", null, "order-investigation",
                "{\"from\":\"coordinator\",\"to\":\"order\",\"taskId\":\"order-investigation\","
                        + "\"objective\":\"核验订单\"}", "2026-12-17 10:00:01"));
        events.add(event(4L, "llm.completed", "order", null,
                "{\"agentId\":\"order\",\"role\":\"INVESTIGATOR\",\"stage\":\"investigate\","
                        + "\"promptTokens\":10,\"completionTokens\":5,\"totalTokens\":15,"
                        + "\"promptDigest\":\"abc123\",\"responseDigest\":\"def456\","
                        + "\"token\":\"SENTINEL-TOKEN\",\"apiKey\":\"SENTINEL-APIKEY\","
                        + "\"prompt\":\"RAW-PROMPT-SENTINEL\",\"response\":\"RAW-RESPONSE-SENTINEL\"}",
                "2026-12-17 10:00:02"));
        events.add(event(5L, "agent.message", null, "order-investigation",
                "{\"from\":\"order\",\"to\":\"coordinator\",\"taskId\":\"order-investigation\","
                        + "\"kind\":\"result\",\"summary\":\"完成\"}", "2026-12-17 10:00:03"));
        events.add(event(6L, "agent.completed", "order", null,
                "{\"agentId\":\"order\",\"status\":\"DONE\"}", "2026-12-17 10:00:04"));
        events.add(event(7L, "run_completed", null, null,
                "{\"runId\":9}", "2026-12-17 10:00:05"));
        return events;
    }

    private static Map<String, Object> event(long seq, String type, String agentId, String taskId,
                                             String payload, String createTime) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("seq", seq);
        row.put("event_type", type);
        row.put("agent_id", agentId);
        row.put("task_id", taskId);
        row.put("payload", payload);
        row.put("create_time", Timestamp.valueOf(createTime));
        return row;
    }
}
