package com.dev.mall.admin.ops.quality;

import com.dev.mall.admin.ops.quality.OpsQualityController;

import com.dev.mall.admin.shared.client.MallAiOpsClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 规则质量账本代理（不启容器）：时间窗守卫、上游响应透传、代理异常 503。
 */
@DisplayName("规则质量账本代理：参数/透传/异常")
class OpsQualityControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private MallAiOpsClient client;
    private OpsQualityController controller;

    @BeforeEach
    void setUp() {
        client = mock(MallAiOpsClient.class);
        controller = new OpsQualityController(client);
    }

    @Test
    void invalidWindowIsRejectedBeforeCallingUpstream() throws Exception {
        ResponseEntity<JsonNode> low = controller.ledger(0);
        ResponseEntity<JsonNode> high = controller.ledger(366);
        assertThat(low.getStatusCode().value()).isEqualTo(400);
        assertThat(low.getBody().at("/data/reason").asText()).isEqualTo("QUALITY_WINDOW_INVALID");
        assertThat(high.getStatusCode().value()).isEqualTo(400);
        verify(client, never()).qualityLedger(any(), anyInt());
    }

    @Test
    void ledgerPassesDaysAndReturnsUpstreamBody() throws Exception {
        JsonNode body = JSON.readTree("{\"code\":200,\"message\":\"success\",\"data\":{\"total\":{\"events\":2}}}");
        when(client.qualityLedger("svc:admin-proxy", 7))
                .thenReturn(new MallAiOpsClient.AiResponse(200, Map.of(), body));

        ResponseEntity<JsonNode> response = controller.ledger(7);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).isEqualTo(body);
        verify(client).qualityLedger("svc:admin-proxy", 7);
    }

    @Test
    void proxyFailureIs503InsteadOfEmptyLedger() throws Exception {
        when(client.qualityLedger(any(), anyInt())).thenThrow(new java.io.IOException("ai down"));

        ResponseEntity<JsonNode> response = controller.ledger(30);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody().at("/data/reason").asText()).isEqualTo("QUALITY_LEDGER_UNAVAILABLE");
    }
}
