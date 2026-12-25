package com.dev.mall.portal.comment.service;

import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.portal.comment.dao.PortalCommentAiDao;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 商详页评论 AI 摘要：mall-portal 对 mall-ai 摘要接口（{@code /analysis/summary}）的透传行为。
 * mall-ai 对端用 JDK 内置 {@link HttpServer} 起真实 HTTP 桩服务模拟；纯单测，不起容器。
 *
 * <p>覆盖五件事：① 功能未配置（base-url 为空）⇒ 返回 `summary-disabled` 且一次都不查库；
 * ② 发给 mall-ai 的请求体恰好四个键（productId/productName/aspects/analyzedCount），维度行
 * 用对端的驼峰键名——脱敏纪律是本侧不塞评论原文；③ 维度行超过 50 条由服务层截断（对端对超长输入是整条拒绝）；
 * ④ 对端按设计拒绝作答（data 为 null + reason）时响应原样透传给调用方；
 * ⑤ 对端 5xx / 不可达 ⇒ 返回降级形状（http-500 / unreachable），不抛异常。
 */
class CommentAiSummaryServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final PortalCommentAiDao commentAiDao = mock(PortalCommentAiDao.class);
    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private CommentAiSummaryService serviceOn(String baseUrl) {
        return new CommentAiSummaryService(commentAiDao, productMapper, objectMapper, baseUrl, "tok");
    }

    private void stubMallAi(int status, String body, AtomicReference<String> capturedBody) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/analysis/summary", exchange -> {
            byte[] req = exchange.getRequestBody().readAllBytes();
            if (capturedBody != null) {
                capturedBody.set(new String(req, StandardCharsets.UTF_8));
            }
            byte[] resp = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
    }

    private void stubRawMaterials() {
        PmsProduct product = new PmsProduct();
        product.setName("小米手机");
        when(productMapper.selectByPrimaryKey(27L)).thenReturn(product);
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("aspect", "物流");
        row.put("positiveCount", 3);
        row.put("negativeCount", 1);
        rows.add(row);
        when(commentAiDao.selectAspectRowsForSummary(27L)).thenReturn(rows);
        when(commentAiDao.countAnalyzedComments(27L)).thenReturn(3);
    }

    @Test
    @DisplayName("批177 判据①：base-url 未配 ⇒ summary-disabled 且一次都不查库（功能未开不是错误）")
    void disabledWhenBaseUrlMissing() {
        Map<String, Object> got = serviceOn("").productSummary(27L);

        assertThat(got).containsEntry("reason", "summary-disabled");
        verifyNoInteractions(commentAiDao, productMapper);
    }

    @Test
    @DisplayName("批177 判据②：请求体恰好四键 + 驼峰维度键 + 商品名服务端取；data 原样透传")
    void requestShapeAndPayloadPassthrough() throws IOException {
        stubRawMaterials();
        AtomicReference<String> captured = new AtomicReference<>();
        stubMallAi(200, "{\"code\":200,\"message\":\"success\",\"data\":{\"summary\":\"大家夸物流\",\"basedOn\":3,\"pros\":[\"物流快\"],\"cons\":[],\"cached\":false,\"traceId\":\"t1\"}}", captured);

        Map<String, Object> got = serviceOn("http://127.0.0.1:" + server.getAddress().getPort()).productSummary(27L);

        assertThat(got).containsEntry("summary", "大家夸物流").containsEntry("basedOn", 3).containsEntry("traceId", "t1");
        JsonNode sent = objectMapper.readTree(captured.get());
        assertThat(sent.size()).as("请求体必须是 mall-ai SummaryBody 认得的四键，⛔ 不塞别的").isEqualTo(4);
        assertThat(sent.fieldNames()).toIterable()
                .containsExactly("productId", "productName", "aspects", "analyzedCount");
        assertThat(sent.get("productName").asText()).isEqualTo("小米手机");
        assertThat(sent.get("analyzedCount").asInt()).isEqualTo(3);
        assertThat(sent.get("aspects").get(0).fieldNames()).toIterable()
                .containsExactly("aspect", "positiveCount", "negativeCount");
        assertThat(sent.get("aspects").get(0).get("positiveCount").asInt()).isEqualTo(3);
    }

    @Test
    @DisplayName("批177 判据③：聚合行超 50 ⇒ 服务层截到 50（对面 max_length=50 超了整条拒）")
    void aspectRowsCappedAtFifty() throws IOException {
        PmsProduct product = new PmsProduct();
        product.setName("x");
        when(productMapper.selectByPrimaryKey(27L)).thenReturn(product);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("aspect", "维度" + i);
            row.put("positiveCount", 1);
            row.put("negativeCount", 0);
            rows.add(row);
        }
        when(commentAiDao.selectAspectRowsForSummary(27L)).thenReturn(rows);
        when(commentAiDao.countAnalyzedComments(27L)).thenReturn(3);
        AtomicReference<String> captured = new AtomicReference<>();
        stubMallAi(200, "{\"code\":200,\"data\":{\"summary\":\"s\"}}", captured);

        serviceOn("http://127.0.0.1:" + server.getAddress().getPort()).productSummary(27L);

        assertThat(objectMapper.readTree(captured.get()).get("aspects").size()).isEqualTo(50);
    }

    @Test
    @DisplayName("批177 判据④：对面按设计不出话（data:null + reason）⇒ 原样递 {reason, cached:false}")
    void insufficientEvidencePassesThrough() throws IOException {
        stubRawMaterials();
        stubMallAi(200, "{\"code\":200,\"message\":\"success\",\"data\":null,\"reason\":\"insufficient-evidence\",\"cached\":false}", null);

        Map<String, Object> got = serviceOn("http://127.0.0.1:" + server.getAddress().getPort()).productSummary(27L);

        assertThat(got).containsEntry("reason", "insufficient-evidence").containsEntry("cached", false);
    }

    @Test
    @DisplayName("批177 判据⑤：对面 500 / 连不上 ⇒ 降级形状（http-500 / unreachable），⛔ 不抛、商详页照常")
    void downstreamFailuresDegrade() throws IOException {
        stubRawMaterials();
        stubMallAi(500, "{\"code\":500}", null);

        Map<String, Object> got500 = serviceOn("http://127.0.0.1:" + server.getAddress().getPort()).productSummary(27L);
        assertThat(got500).containsEntry("reason", "http-500");

        Map<String, Object> gotDown = serviceOn("http://127.0.0.1:1").productSummary(27L);
        assertThat(gotDown).containsEntry("reason", "unreachable");
    }
}
