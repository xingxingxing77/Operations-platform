package com.dev.mall.admin.ops.runbook;

import com.dev.mall.admin.ops.runbook.OpsRunbookController;

import com.dev.mall.admin.shared.client.MallAiOpsClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * L6-3 知识库代理（不启容器）：参数守卫、上游状态码透传、代理异常 503。
 *
 * <p>⛔ 任何失败都不能折成"没有命中"：上游 410/409 必须原样回来，参数错在 admin 就地 400。
 */
@DisplayName("L6-3 知识库代理：参数/状态码/异常")
class OpsRunbookControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private MallAiOpsClient client;
    private OpsRunbookController controller;

    @BeforeEach
    void setUp() {
        client = mock(MallAiOpsClient.class);
        controller = new OpsRunbookController();
        ReflectionTestUtils.setField(controller, "aiClient", client);
    }

    @Test
    void searchPassesValidatedQueryAndReturnsUpstreamBody() throws Exception {
        JsonNode body = JSON.readTree("{\"code\":200,\"message\":\"OK\",\"data\":{\"items\":[]}}");
        when(client.runbookSearch(eq("svc:admin-proxy"), contains("q=%E6%94%AF%E4%BB%98")))
                .thenReturn(new MallAiOpsClient.AiResponse(200, Map.of(), body));

        ResponseEntity<JsonNode> response = controller.search("支付回调", 1, 20, "7");
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).isEqualTo(body);
        verify(client).runbookSearch(eq("svc:admin-proxy"), contains("page=1"));
    }

    @Test
    void invalidParamsAreRejectedBeforeCallingUpstream() throws Exception {
        assertThat(controller.search("", 1, 20, null).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.search("x", 0, 20, null).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.search("x", 1, 51, null).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.search("x", 11, 50, null).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.search("x".repeat(257), 1, 20, null).getStatusCode().value()).isEqualTo(400);
        verify(client, never()).runbookSearch(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void upstreamGoneIsPassedThrough() throws Exception {
        JsonNode body = JSON.readTree("{\"code\":410,\"message\":\"withdrawn\",\"data\":{\"reason\":\"withdrawn\"}}");
        when(client.runbookChunk(eq("svc:admin-proxy"), eq("RB-1"), eq("version=v1")))
                .thenReturn(new MallAiOpsClient.AiResponse(410, Map.of(), body));
        ResponseEntity<JsonNode> response = controller.chunk("RB-1", "v1", null);
        assertThat(response.getStatusCode().value()).isEqualTo(410);
        assertThat(response.getBody().at("/data/reason").asText()).isEqualTo("withdrawn");
    }

    @Test
    void proxyFailureIs503NotEmptyResult() throws Exception {
        when(client.runbookSearch(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenThrow(new java.io.IOException("ai down"));
        ResponseEntity<JsonNode> response = controller.search("x", 1, 20, null);
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody().at("/data/reason").asText()).isEqualTo("runbook-proxy-unavailable");
    }
}
