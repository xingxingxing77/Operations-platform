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
 * Z-P4 按服务最近样本链路读口 {@code GET /ops/observability/service-traces} 的集成测试：
 * <ul>
 *   <li>未登录 401、商家令牌 403；</li>
 *   <li>service/window/limit 非法 400 固定码；</li>
 *   <li>真实窗口 trace 返回最近优先摘要、字段白名单、无敏感 tag/凭据；无数据 200 空列表；</li>
 *   <li>Zipkin 未配置/坏响应 ⇒ 200 + partial=true + 固定 errors + 空列表；达到 trace 预算 ⇒ truncated + warning。</li>
 * </ul>
 *
 * <p>Zipkin 用 {@code @MockBean ZipkinTraceStore} 顶替（不连真 Zipkin）；本类仍走 admin 完整上下文与
 * 登录守卫，所以需要 {@code AdminItMiddleware} 起的中间件容器。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-service-traces-token",
        "mall.ops.repair.precheck-secret=it-service-traces-precheck",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
        "mall.ops.observability.env=dev",
        "mall.ops.observability.service-map.trace-limit=3",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class)
class OpsServiceTracesIT {

    private static final long IT_MERCHANT_ID = 998_999_313L;
    private static final String PATH = "/ops/observability/service-traces";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ZipkinTraceStore zipkinTraceStore;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.register(registry);
    }

    private static TraceStore.SpanView span(String id, String parentId, String service, String operation,
                                           String startAt, long durationUs, Map<String, String> tags) {
        return new TraceStore.SpanView(id, parentId, service, operation, startAt, durationUs, "SERVER", tags);
    }

    private static TraceWindowStore.WindowTrace sampleTrace(String traceId, String startAt, boolean error) {
        return new TraceWindowStore.WindowTrace(traceId, List.of(
                span("gw-" + traceId, null, "mall-gateway", "GET /order/detail?token=SENTINEL-IT-TOKEN",
                        startAt, 10_000L, Map.of(
                                "authorization", "Bearer SENTINEL-IT-TOKEN", "safe", "ok")),
                span("po-" + traceId, "gw-" + traceId, "mall-portal", "SELECT trade_order",
                        startAt.replace("Z", ".005Z"), 20_000L, error ? Map.of("error", "true") : Map.of())));
    }

    @BeforeEach
    void stubs() {
        TraceWindowStore.WindowTrace trace = sampleTrace("trace-it-1", "2026-12-17T00:00:00Z", false);
        when(zipkinTraceStore.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(trace), false));
    }

    @Test
    @DisplayName("未登录 401、商家令牌 403")
    void authIsEnforced() throws Exception {
        MvcResult anonymous = mockMvc.perform(get(PATH)
                        .header("Authorization", "Bearer not-a-real-admin-token"))
                .andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
        assertThat(anonymous.getResponse().getContentAsString()).contains("缺少后台登录态");

        String merchantToken = StpMerchantUtil.stpLogic.createLoginSession(IT_MERCHANT_ID);
        try {
            MvcResult merchant = mockMvc.perform(get(PATH)
                            .header("Authorization", "Bearer " + merchantToken))
                    .andReturn();
            assertThat(merchant.getResponse().getStatus()).isEqualTo(403);
            assertThat(merchant.getResponse().getContentAsString()).contains("MERCHANT_REALM_FORBIDDEN");
        } finally {
            StpMerchantUtil.stpLogic.logout(IT_MERCHANT_ID);
        }
    }

    @Test
    @DisplayName("非法 service/window/limit ⇒ 400 固定码")
    void invalidParametersAre400() throws Exception {
        mockMvc.perform(get(PATH))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("SERVICE_TRACES_SERVICE_INVALID")));
        mockMvc.perform(get(PATH).param("service", "mall-gateway").param("window", "2h"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("SERVICE_TRACES_WINDOW_INVALID")));
        mockMvc.perform(get(PATH).param("service", "mall-gateway").param("limit", "51"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("SERVICE_TRACES_LIMIT_INVALID")));
        mockMvc.perform(get(PATH).param("service", "mall-gateway").param("limit", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("SERVICE_TRACES_LIMIT_INVALID")));
    }

    @Test
    @DisplayName("最近优先摘要字段白名单、coverage 形状、无敏感 tag")
    void returnsRecentTraceSummariesFromZipkin() throws Exception {
        TraceWindowStore.WindowTrace older = sampleTrace("trace-it-old", "2026-12-17T00:00:00Z", false);
        TraceWindowStore.WindowTrace newer = sampleTrace("trace-it-new", "2026-12-17T00:05:00Z", true);
        when(zipkinTraceStore.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(older, newer), false));

        MvcResult result = mockMvc.perform(get(PATH)
                        .param("service", "mall-gateway")
                        .param("window", "15m")
                        .param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.source").value("zipkin"))
                .andExpect(jsonPath("$.data.service").value("mall-gateway"))
                .andExpect(jsonPath("$.data.window").value("15m"))
                .andExpect(jsonPath("$.data.env").value("dev"))
                .andExpect(jsonPath("$.data.limit").value(10))
                .andExpect(jsonPath("$.data.partial").value(false))
                .andExpect(jsonPath("$.data.traces.length()").value(2))
                .andExpect(jsonPath("$.data.traces[0].trace_id").value("trace-it-new"))
                .andExpect(jsonPath("$.data.traces[0].entry_operation").value("GET /order/detail"))
                .andExpect(jsonPath("$.data.traces[0].start_at").value("2026-12-17T00:05:00Z"))
                .andExpect(jsonPath("$.data.traces[0].duration_us").value(25_000))
                .andExpect(jsonPath("$.data.traces[0].error").value(true))
                .andExpect(jsonPath("$.data.traces[0].span_count").value(2))
                .andExpect(jsonPath("$.data.traces[1].trace_id").value("trace-it-old"))
                .andExpect(jsonPath("$.data.traces[1].error").value(false))
                .andExpect(jsonPath("$.data.coverage.metric_basis").value("span_count"))
                .andReturn();

        JsonNode data = JSON.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.path("coverage").path("traces_scanned").asInt()).isEqualTo(2);
        assertThat(data.path("coverage").path("truncated").asBoolean()).isFalse();
        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain("SENTINEL-IT-TOKEN").doesNotContain("authorization")
                .doesNotContain("Bearer").doesNotContain("\"tags\"");
    }

    @Test
    @DisplayName("窗口内无 trace ⇒ 200 空列表，不假装 404")
    void emptyWindowIsHonestEmptyState() throws Exception {
        when(zipkinTraceStore.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(), false));
        mockMvc.perform(get(PATH).param("service", "mall-gateway"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.partial").value(false))
                .andExpect(jsonPath("$.data.traces.length()").value(0))
                .andExpect(jsonPath("$.data.coverage.traces_scanned").value(0))
                .andExpect(jsonPath("$.data.coverage.truncated").value(false));
    }

    @Test
    @DisplayName("Zipkin 未配置/坏响应 ⇒ 200 partial=true + 固定 errors + 空列表")
    void zipkinFailureIsPartialNot500() throws Exception {
        when(zipkinTraceStore.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.failure(
                        TraceStore.Status.NOT_CONFIGURED, "ZIPKIN_NOT_CONFIGURED"));
        mockMvc.perform(get(PATH).param("service", "mall-gateway"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.partial").value(true))
                .andExpect(jsonPath("$.data.errors[0].source").value("zipkin"))
                .andExpect(jsonPath("$.data.errors[0].code").value("ZIPKIN_NOT_CONFIGURED"))
                .andExpect(jsonPath("$.data.errors[0].retryable").value(false))
                .andExpect(jsonPath("$.data.traces.length()").value(0));

        when(zipkinTraceStore.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.failure(
                        TraceStore.Status.UNAVAILABLE, "ZIPKIN_BAD_BODY"));
        mockMvc.perform(get(PATH).param("service", "mall-gateway"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.partial").value(true))
                .andExpect(jsonPath("$.data.errors[0].code").value("ZIPKIN_BAD_BODY"))
                .andExpect(jsonPath("$.data.errors[0].retryable").value(true))
                .andExpect(jsonPath("$.data.traces.length()").value(0));
    }

    @Test
    @DisplayName("达到 trace 预算 ⇒ truncated=true + warnings 含 TRACE_LIMIT_REACHED + partial=true")
    void traceBudgetTruncation() throws Exception {
        TraceWindowStore.WindowTrace t1 = sampleTrace("trace-it-a", "2026-12-17T00:00:00Z", false);
        TraceWindowStore.WindowTrace t2 = sampleTrace("trace-it-b", "2026-12-17T00:01:00Z", false);
        TraceWindowStore.WindowTrace t3 = sampleTrace("trace-it-c", "2026-12-17T00:02:00Z", false);
        when(zipkinTraceStore.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(t1, t2, t3), false));

        mockMvc.perform(get(PATH).param("service", "mall-gateway"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.partial").value(true))
                .andExpect(jsonPath("$.data.errors.length()").value(0))
                .andExpect(jsonPath("$.data.coverage.trace_limit").value(3))
                .andExpect(jsonPath("$.data.coverage.traces_scanned").value(3))
                .andExpect(jsonPath("$.data.coverage.truncated").value(true))
                .andExpect(jsonPath("$.data.coverage.warnings[0]").value("TRACE_LIMIT_REACHED"));
    }
}
