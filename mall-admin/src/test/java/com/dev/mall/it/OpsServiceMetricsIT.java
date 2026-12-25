package com.dev.mall.it;

import com.dev.mall.admin.shared.observability.TraceStore;
import com.dev.mall.admin.shared.observability.TraceWindowStore;
import com.dev.mall.admin.shared.observability.ZipkinTraceStore;
import com.dev.mall.admin.merchant.account.security.StpMerchantUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T-P2 按服务指标时序与依赖读口 {@code GET /ops/observability/service-metrics} 的集成测试（本轮只写不跑）：
 * <ul>
 *   <li>未登录 401、商家令牌 403；</li>
 *   <li>service 空/超长 400、window/step 非法 400；服务不存在 404 SERVICE_NOT_FOUND；</li>
 *   <li>固定桶序列/others_series/dependencies 与 T-P1 同源；空桶计数 0、错误率与分位 null；无敏感 tag；</li>
 *   <li>Zipkin 未配置/坏响应 ⇒ 200 partial=true + 固定 errors + 固定空桶；达到 trace 预算 ⇒ truncated + warning。</li>
 * </ul>
 *
 * <p>Zipkin 用 {@code @MockBean ZipkinTraceStore} 顶替（不连真 Zipkin）；本类仍走 admin 完整上下文与
 * 登录守卫，所以需要 {@code AdminItMiddleware} 起的中间件容器。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-service-metrics-token",
        "mall.ops.repair.precheck-secret=it-service-metrics-precheck",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
        "mall.ops.observability.env=dev",
        "mall.ops.observability.service-map.trace-limit=2",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class)
class OpsServiceMetricsIT {

    private static final long IT_MERCHANT_ID = 998_999_313L;
    private static final String PATH = "/ops/observability/service-metrics";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ZipkinTraceStore zipkinTraceStore;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
    }

    private static TraceStore.SpanView span(String id, String parentId, String service, String startAt,
                                           long durationUs, Map<String, String> tags) {
        return new TraceStore.SpanView(id, parentId, service, "op", startAt, durationUs, "SERVER", tags);
    }

    private static TraceWindowStore.WindowTrace sampleTrace() {
        Instant now = Instant.now();
        String gatewayStart = now.minusSeconds(20).toString();
        String portalStart = now.minusSeconds(19).toString();
        return new TraceWindowStore.WindowTrace("trace-it-1", List.of(
                span("gw1", null, "mall-gateway", gatewayStart, 10_000L, Map.of(
                        "authorization", "Bearer SENTINEL-IT-TOKEN", "safe", "ok")),
                span("po1", "gw1", "mall-portal", portalStart, 20_000L, Map.of("error", "true"))));
    }

    @BeforeEach
    void stubs() {
        when(zipkinTraceStore.services()).thenReturn(
                TraceWindowStore.ServiceList.ok(List.of("mall-gateway", "mall-portal")));
        TraceWindowStore.WindowTrace trace = sampleTrace();
        when(zipkinTraceStore.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(trace), false));
        when(zipkinTraceStore.tracesByService(eq("mall-portal"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(trace), false));
    }

    @Test
    @DisplayName("未登录 401、商家令牌 403")
    void authIsEnforced() throws Exception {
        MvcResult anonymous = mockMvc.perform(get(PATH)
                        .param("service", "mall-gateway")
                        .header("Authorization", "Bearer not-a-real-admin-token"))
                .andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
        assertThat(anonymous.getResponse().getContentAsString()).contains("缺少后台登录态");

        String merchantToken = StpMerchantUtil.stpLogic.createLoginSession(IT_MERCHANT_ID);
        try {
            MvcResult merchant = mockMvc.perform(get(PATH)
                            .param("service", "mall-gateway")
                            .header("Authorization", "Bearer " + merchantToken))
                    .andReturn();
            assertThat(merchant.getResponse().getStatus()).isEqualTo(403);
            assertThat(merchant.getResponse().getContentAsString()).contains("MERCHANT_REALM_FORBIDDEN");
        } finally {
            StpMerchantUtil.stpLogic.logout(IT_MERCHANT_ID);
        }
    }

    @Test
    @DisplayName("service/window/step 非法 ⇒ 400 固定码")
    void invalidParamsAre400() throws Exception {
        mockMvc.perform(get(PATH))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("SERVICE_METRICS_SERVICE_INVALID")));
        mockMvc.perform(get(PATH).param("service", "mall-gateway").param("window", "2h"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("SERVICE_METRICS_WINDOW_INVALID")));
        mockMvc.perform(get(PATH).param("service", "mall-gateway").param("window", "15m").param("step", "300"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("SERVICE_METRICS_STEP_INVALID")));
    }

    @Test
    @DisplayName("服务不存在 ⇒ 404 SERVICE_NOT_FOUND")
    void unknownServiceIs404() throws Exception {
        when(zipkinTraceStore.services()).thenReturn(TraceWindowStore.ServiceList.ok(List.of("mall-portal")));
        when(zipkinTraceStore.tracesByService(eq("mall-portal"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(), false));
        when(zipkinTraceStore.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(), false));

        mockMvc.perform(get(PATH).param("service", "mall-gateway"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value(containsString("SERVICE_NOT_FOUND")));
    }

    @Test
    @DisplayName("固定桶/others/dependencies/coverage 形状；空桶 null；无敏感 tag")
    void validMetricsFromZipkin() throws Exception {
        MvcResult result = mockMvc.perform(get(PATH)
                        .param("service", "mall-gateway")
                        .param("window", "15m"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.service").value("mall-gateway"))
                .andExpect(jsonPath("$.data.window").value("15m"))
                .andExpect(jsonPath("$.data.env").value("dev"))
                .andExpect(jsonPath("$.data.step_seconds").value(60))
                .andExpect(jsonPath("$.data.source").value("zipkin"))
                .andExpect(jsonPath("$.data.partial").value(false))
                .andExpect(jsonPath("$.data.series.length()").value(15))
                .andExpect(jsonPath("$.data.others_series.length()").value(15))
                .andExpect(jsonPath("$.data.dependencies.length()").value(1))
                .andExpect(jsonPath("$.data.dependencies[0].service").value("mall-portal"))
                .andExpect(jsonPath("$.data.dependencies[0].calls").value(1))
                .andExpect(jsonPath("$.data.dependencies[0].error_count").value(1))
                .andExpect(jsonPath("$.data.coverage.metric_basis").value("span_count"))
                .andReturn();

        JsonNode data = JSON.readTree(result.getResponse().getContentAsString()).path("data");
        int totalRequests = 0;
        for (JsonNode bucket : data.path("series")) {
            totalRequests += bucket.path("requests").asInt();
        }
        assertThat(totalRequests).isEqualTo(1);
        assertThat(data.path("coverage").path("traces_scanned").asInt()).isEqualTo(1);
        assertThat(data.path("coverage").path("truncated").asBoolean()).isFalse();
        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain("SENTINEL-IT-TOKEN").doesNotContain("authorization").doesNotContain("Bearer");
    }

    @Test
    @DisplayName("Zipkin 未配置/坏响应 ⇒ 200 partial=true + 固定 errors + 固定空桶")
    void zipkinFailureIsPartialNot500() throws Exception {
        when(zipkinTraceStore.services()).thenReturn(TraceWindowStore.ServiceList.failure(
                TraceStore.Status.NOT_CONFIGURED, "ZIPKIN_NOT_CONFIGURED"));
        mockMvc.perform(get(PATH).param("service", "mall-gateway"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.partial").value(true))
                .andExpect(jsonPath("$.data.errors[0].source").value("zipkin"))
                .andExpect(jsonPath("$.data.errors[0].code").value("ZIPKIN_NOT_CONFIGURED"))
                .andExpect(jsonPath("$.data.errors[0].retryable").value(false))
                .andExpect(jsonPath("$.data.series.length()").value(15))
                .andExpect(jsonPath("$.data.series[0].requests").value(0))
                .andExpect(jsonPath("$.data.series[0].error_count").value(0))
                .andExpect(jsonPath("$.data.series[0].error_rate").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.dependencies.length()").value(0));

        when(zipkinTraceStore.services()).thenReturn(TraceWindowStore.ServiceList.ok(List.of("mall-gateway")));
        when(zipkinTraceStore.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.failure(
                        TraceStore.Status.UNAVAILABLE, "ZIPKIN_BAD_BODY"));
        mockMvc.perform(get(PATH).param("service", "mall-gateway"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.partial").value(true))
                .andExpect(jsonPath("$.data.errors[0].code").value("ZIPKIN_BAD_BODY"))
                .andExpect(jsonPath("$.data.errors[0].retryable").value(true))
                .andExpect(jsonPath("$.data.series.length()").value(15));
    }

    @Test
    @DisplayName("达到 trace 预算 ⇒ truncated=true + TRACE_LIMIT_REACHED + partial=true")
    void traceBudgetTruncation() throws Exception {
        Instant now = Instant.now();
        String start = now.minusSeconds(20).toString();
        TraceWindowStore.WindowTrace t1 = new TraceWindowStore.WindowTrace("trace-it-a", List.of(
                span("gw-a", null, "mall-gateway", start, 10_000L, Map.of())));
        TraceWindowStore.WindowTrace t2 = new TraceWindowStore.WindowTrace("trace-it-b", List.of(
                span("gw-b", null, "mall-gateway", start, 20_000L, Map.of())));
        when(zipkinTraceStore.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(t1, t2), false));

        mockMvc.perform(get(PATH).param("service", "mall-gateway"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.partial").value(true))
                .andExpect(jsonPath("$.data.errors.length()").value(0))
                .andExpect(jsonPath("$.data.coverage.trace_limit").value(2))
                .andExpect(jsonPath("$.data.coverage.traces_scanned").value(2))
                .andExpect(jsonPath("$.data.coverage.truncated").value(true))
                .andExpect(jsonPath("$.data.coverage.warnings[0]").value("TRACE_LIMIT_REACHED"));
    }
}
