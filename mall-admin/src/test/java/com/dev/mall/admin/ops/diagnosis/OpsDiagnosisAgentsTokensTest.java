package com.dev.mall.admin.ops.diagnosis;

import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisRepository;
import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisService;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.client.PortalAiTicketClient;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * `/agents` 的 tokens 聚合口径（不连库）：从 llm.completed 事件按 agentId 累加 totalTokens，
 * 无事件 / 无 usage / totalTokens 缺失时保持 null（⛔ 0）。
 */
class OpsDiagnosisAgentsTokensTest {

    @Test
    @DisplayName("tokens：llm.completed 按 agentId 累加 totalTokens；无事件/无 usage 保持 null")
    void agentsTokensAggregateFromLlmCompleted() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        OpsDiagnosisRepository repository = mock(OpsDiagnosisRepository.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(repository.runExists(conn, 9L)).thenReturn(true);
        List<Map<String, Object>> events = new ArrayList<>();
        events.add(event("agent.started",
                "{\"agentId\":\"order\",\"role\":\"INVESTIGATOR\",\"taskId\":\"order-investigation\"}"));
        events.add(event("llm.completed",
                "{\"agentId\":\"order\",\"role\":\"INVESTIGATOR\",\"stage\":\"investigate\","
                        + "\"promptTokens\":60,\"completionTokens\":40,\"totalTokens\":100}"));
        events.add(event("llm.completed",
                "{\"agentId\":\"order\",\"role\":\"INVESTIGATOR\",\"stage\":\"followup\","
                        + "\"promptTokens\":20,\"completionTokens\":30,\"totalTokens\":50}"));
        events.add(event("agent.started",
                "{\"agentId\":\"payment\",\"role\":\"INVESTIGATOR\",\"taskId\":\"payment-investigation\"}"));
        events.add(event("llm.completed",
                "{\"agentId\":\"payment\",\"role\":\"INVESTIGATOR\",\"stage\":\"investigate\","
                        + "\"promptTokens\":null,\"completionTokens\":null,\"totalTokens\":null}"));
        events.add(event("agent.started",
                "{\"agentId\":\"stock\",\"role\":\"INVESTIGATOR\",\"taskId\":\"stock-investigation\"}"));
        events.add(event("llm.completed",
                "{\"agentId\":\"stock\",\"role\":\"INVESTIGATOR\",\"stage\":\"investigate\","
                        + "\"promptTokens\":5,\"completionTokens\":5}"));
        when(repository.events(conn, 9L)).thenReturn(events);

        OpsDiagnosisService service = new OpsDiagnosisService(
                dataSource, repository, mock(PortalAiTicketClient.class), null);
        CommonResult<List<Map<String, Object>>> result = service.agents(9L);
        assertThat(result.getCode()).isEqualTo(200L);
        List<Map<String, Object>> agents = result.getData();
        assertThat(agents).hasSize(3);

        Map<String, Object> order = byAgent(agents, "order");
        assertThat(order.get("tokens")).isEqualTo(150L);
        assertThat(order.get("tool_calls")).isEqualTo(0);
        Map<String, Object> payment = byAgent(agents, "payment");
        assertThat(payment.containsKey("tokens")).as("无 usage 时键仍存在").isTrue();
        assertThat(payment.get("tokens")).as("无 usage 保持 null（⛔ 0）").isNull();
        Map<String, Object> stock = byAgent(agents, "stock");
        assertThat(stock.containsKey("tokens")).isTrue();
        assertThat(stock.get("tokens")).as("totalTokens 缺失保持 null（⛔ 0）").isNull();
    }

    private static Map<String, Object> byAgent(List<Map<String, Object>> agents, String agentId) {
        return agents.stream().filter(a -> agentId.equals(a.get("agent_id"))).findFirst()
                .orElseThrow(() -> new AssertionError("缺 agent " + agentId));
    }

    private static Map<String, Object> event(String type, String payload) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("event_type", type);
        row.put("payload", payload);
        return row;
    }
}
