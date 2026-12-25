package com.dev.mall.admin.shared.observability;

import com.dev.mall.admin.ops.observability.OpsObservabilityController;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.observability.TraceStore;
import com.dev.mall.admin.shared.observability.TraceWindowStore;
import com.dev.mall.admin.ops.observability.OpsObservabilityRepository;
import com.dev.mall.admin.ops.observability.OpsObservabilityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * T-P2 按服务指标时序与依赖读口（控制器 + 业务层，不连真 Zipkin、不连库）：
 * <ol>
 *   <li>service 空/超长 400、window 非法 400、step 非法 400；四档窗口固定步长/桶数；</li>
 *   <li>服务不在服务列表且窗口内无 span ⇒ 404 SERVICE_NOT_FOUND；Zipkin 故障 partial 不假装 404、不抛 500；</li>
 *   <li>固定桶空桶语义、others 排除自身、dependencies 与 T-P1 边同源、截断标记、无敏感 tag；</li>
 *   <li>mall.ops.enabled 门控与 /ops/observability/service-metrics GET 映射在位。</li>
 * </ol>
 */
@DisplayName("T-P2 按服务指标时序与依赖读口")
class OpsServiceMetricsControllerTest {

    /** 同时具备单 trace 与窗口读能力的测试替身。 */
    private interface StubTraceStore extends TraceStore, TraceWindowStore {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-17T12:30:00Z");

    private StubTraceStore store;
    private OpsObservabilityService service;
    private OpsObservabilityController controller;

    @BeforeEach
    void setUp() {
        store = mock(StubTraceStore.class);
        service = newService(store, "dev", 2000);
        controller = new OpsObservabilityController(service);
    }

    private static OpsObservabilityService newService(StubTraceStore store, String env, int limit) {
        OpsObservabilityService created = new OpsObservabilityService(
                new OpsObservabilityRepository(null, new ObjectMapper()), store, null, env, limit);
        ReflectionTestUtils.setField(created, "clock", Clock.fixed(NOW, ZoneOffset.UTC));
        return created;
    }

    private static TraceStore.SpanView span(String id, String parentId, String service, String startAt,
                                           long durationUs, Map<String, String> tags) {
        return new TraceStore.SpanView(id, parentId, service, "op", startAt, durationUs, "SERVER", tags);
    }

    @Test
    @DisplayName("service 非法 ⇒ 400 SERVICE_METRICS_SERVICE_INVALID；window/step 非法 ⇒ 400 固定码")
    void parameterValidation() {
        StubTraceStore untouched = mock(StubTraceStore.class);
        OpsObservabilityController strict = new OpsObservabilityController(newService(untouched, "dev", 2000));

        for (String invalidService : List.of("", "   ")) {
            CommonResult<Map<String, Object>> result = strict.serviceMetrics(invalidService, null, null);
            assertThat(result.getCode()).as("service='" + invalidService + "'").isEqualTo(400);
            assertThat(result.getMessage()).isEqualTo("SERVICE_METRICS_SERVICE_INVALID");
        }
        CommonResult<Map<String, Object>> nullService = strict.serviceMetrics(null, null, null);
        assertThat(nullService.getCode()).isEqualTo(400);
        assertThat(nullService.getMessage()).isEqualTo("SERVICE_METRICS_SERVICE_INVALID");
        CommonResult<Map<String, Object>> tooLong =
                strict.serviceMetrics("s".repeat(65), null, null);
        assertThat(tooLong.getCode()).isEqualTo(400);
        assertThat(tooLong.getMessage()).isEqualTo("SERVICE_METRICS_SERVICE_INVALID");

        for (String invalidWindow : List.of("2h", "abc", "15M")) {
            CommonResult<Map<String, Object>> result = strict.serviceMetrics("mall-gateway", invalidWindow, null);
            assertThat(result.getCode()).as(invalidWindow).isEqualTo(400);
            assertThat(result.getMessage()).isEqualTo("SERVICE_METRICS_WINDOW_INVALID");
        }
        for (String[] invalidStep : new String[][]{
                {"15m", "7"}, {"15m", "300"}, {"15m", "abc"}, {"1h", "60"}, {"1h", "abc"}}) {
            CommonResult<Map<String, Object>> result =
                    strict.serviceMetrics("mall-gateway", invalidStep[0], invalidStep[1]);
            assertThat(result.getCode()).as(invalidStep[0] + "/" + invalidStep[1]).isEqualTo(400);
            assertThat(result.getMessage()).isEqualTo("SERVICE_METRICS_STEP_INVALID");
        }
        verifyNoInteractions(untouched);
    }

    @Test
    @DisplayName("四档窗口固定 step_seconds 与桶数（15/12/24/24）；step 与窗口匹配时接受；缺省 15m")
    void windowStepAndBucketSkeleton() {
        when(store.services()).thenReturn(TraceWindowStore.ServiceList.ok(List.of("mall-gateway")));
        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(), false));

        String[][] cases = {
                {"15m", "60", "15", "2026-12-17T12:15:00Z"},
                {"1h", "300", "12", "2026-12-17T11:30:00Z"},
                {"6h", "900", "24", "2026-12-17T06:30:00Z"},
                {"24h", "3600", "24", "2026-12-16T12:30:00Z"},
        };
        for (String[] c : cases) {
            CommonResult<Map<String, Object>> result = controller.serviceMetrics("mall-gateway", c[0], null);
            assertThat(result.getCode()).as(c[0]).isEqualTo(200);
            Map<String, Object> data = result.getData();
            assertThat(data.get("window")).isEqualTo(c[0]);
            assertThat(data.get("step_seconds")).isEqualTo(Integer.parseInt(c[1]));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> series = (List<Map<String, Object>>) data.get("series");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> others = (List<Map<String, Object>>) data.get("others_series");
            assertThat(series).as(c[0]).hasSize(Integer.parseInt(c[2]));
            assertThat(others).as(c[0]).hasSize(Integer.parseInt(c[2]));
            assertThat(series.get(0).get("bucket_start")).isEqualTo(c[3]);
        }

        CommonResult<Map<String, Object>> defaultWindow = controller.serviceMetrics("mall-gateway", null, null);
        assertThat(defaultWindow.getData().get("window")).isEqualTo("15m");
        assertThat(defaultWindow.getData().get("step_seconds")).isEqualTo(60);

        assertThat(controller.serviceMetrics("mall-gateway", "15m", "60").getCode()).isEqualTo(200);
        assertThat(controller.serviceMetrics("mall-gateway", "1h", "300").getCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("服务不在服务列表且窗口内无 span ⇒ 404 SERVICE_NOT_FOUND；探测故障 ⇒ partial 不假装 404")
    void serviceNotFoundVsProbeFailure() {
        when(store.services()).thenReturn(TraceWindowStore.ServiceList.ok(List.of("mall-portal")));
        when(store.tracesByService(eq("mall-portal"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(), false));
        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(), false));

        CommonResult<Map<String, Object>> notFound = controller.serviceMetrics("mall-gateway", "15m", null);
        assertThat(notFound.getCode()).isEqualTo(404);
        assertThat(notFound.getMessage()).isEqualTo("SERVICE_NOT_FOUND");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> series = (List<Map<String, Object>>) notFound.getData().get("series");
        assertThat(series).hasSize(15);
        assertThat(series.get(0).get("requests")).isEqualTo(0L);
        assertThat(series.get(0).get("error_rate")).isNull();

        // 探测请求超时：partial=true + errors，不假装 404
        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.failure(
                        TraceStore.Status.UNAVAILABLE, "ZIPKIN_TIMEOUT"));
        CommonResult<Map<String, Object>> probeFailure = controller.serviceMetrics("mall-gateway", "15m", null);
        assertThat(probeFailure.getCode()).isEqualTo(200);
        assertThat(probeFailure.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(probeFailure)).containsEntry("code", "ZIPKIN_TIMEOUT")
                .containsEntry("retryable", true);

        // 服务不在 /services 但探测查到窗口内 span ⇒ 200 而非 404
        TraceWindowStore.WindowTrace trace = new TraceWindowStore.WindowTrace("probe-trace", List.of(
                span("gw1", null, "mall-gateway", "2026-12-17T12:15:10Z", 5_000L, Map.of())));
        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(trace), false));
        CommonResult<Map<String, Object>> probeFound = controller.serviceMetrics("mall-gateway", "15m", null);
        assertThat(probeFound.getCode()).isEqualTo(200);
        assertThat(probeFound.getData().get("partial")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> probeSeries = (List<Map<String, Object>>) probeFound.getData().get("series");
        assertThat(probeSeries.get(0).get("requests")).isEqualTo(1L);
    }

    @Test
    @DisplayName("服务在服务列表但窗口内无 trace ⇒ 200 固定空桶，不假装 404")
    void serviceInListWithNoTracesReturnsEmptyBuckets() {
        when(store.services()).thenReturn(TraceWindowStore.ServiceList.ok(List.of("mall-gateway")));
        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(), false));

        CommonResult<Map<String, Object>> result = controller.serviceMetrics("mall-gateway", "15m", null);
        assertThat(result.getCode()).isEqualTo(200);
        Map<String, Object> data = result.getData();
        assertThat(data.get("partial")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> series = (List<Map<String, Object>>) data.get("series");
        assertThat(series).hasSize(15);
        assertThat(series).allSatisfy(bucket -> {
            assertThat(bucket.get("requests")).isEqualTo(0L);
            assertThat(bucket.get("error_count")).isEqualTo(0L);
            assertThat(bucket.get("error_rate")).isNull();
            assertThat(bucket.get("p50_ms")).isNull();
            assertThat(bucket.get("p90_ms")).isNull();
            assertThat(bucket.get("p99_ms")).isNull();
        });
        assertThat(data.get("dependencies")).isEqualTo(List.of());
    }

    @Test
    @DisplayName("Zipkin 未配置/超时/坏响应 ⇒ 200 partial=true + 固定 errors + 固定空桶")
    void zipkinFailureReturnsPartialWithFixedEmptyBuckets() {
        when(store.services()).thenReturn(TraceWindowStore.ServiceList.failure(
                TraceStore.Status.NOT_CONFIGURED, "ZIPKIN_NOT_CONFIGURED"));
        CommonResult<Map<String, Object>> notConfigured = controller.serviceMetrics("mall-gateway", "15m", null);
        assertThat(notConfigured.getCode()).isEqualTo(200);
        assertThat(notConfigured.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(notConfigured)).containsEntry("source", "zipkin")
                .containsEntry("code", "ZIPKIN_NOT_CONFIGURED").containsEntry("retryable", false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> series = (List<Map<String, Object>>) notConfigured.getData().get("series");
        assertThat(series).hasSize(15);
        assertThat(series.get(0).get("requests")).isEqualTo(0L);
        assertThat(series.get(0).get("error_count")).isEqualTo(0L);
        assertThat(series.get(0).get("error_rate")).isNull();
        assertThat(series.get(0).get("p50_ms")).isNull();
        assertThat(notConfigured.getData().get("dependencies")).isEqualTo(List.of());
        @SuppressWarnings("unchecked")
        Map<String, Object> coverage = (Map<String, Object>) notConfigured.getData().get("coverage");
        assertThat(coverage).containsEntry("trace_limit", 2000)
                .containsEntry("traces_scanned", 0)
                .containsEntry("truncated", false)
                .containsEntry("metric_basis", "span_count")
                .containsEntry("warnings", List.of());

        when(store.services()).thenReturn(TraceWindowStore.ServiceList.failure(
                TraceStore.Status.UNAVAILABLE, "ZIPKIN_TIMEOUT"));
        CommonResult<Map<String, Object>> timeout = controller.serviceMetrics("mall-gateway", "15m", null);
        assertThat(timeout.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(timeout)).containsEntry("code", "ZIPKIN_TIMEOUT").containsEntry("retryable", true);

        when(store.services()).thenReturn(TraceWindowStore.ServiceList.ok(List.of("mall-gateway")));
        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.failure(
                        TraceStore.Status.UNAVAILABLE, "ZIPKIN_BAD_BODY"));
        CommonResult<Map<String, Object>> tracesFailure = controller.serviceMetrics("mall-gateway", "15m", null);
        assertThat(tracesFailure.getCode()).isEqualTo(200);
        assertThat(tracesFailure.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(tracesFailure)).containsEntry("code", "ZIPKIN_BAD_BODY")
                .containsEntry("retryable", true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> failureSeries =
                (List<Map<String, Object>>) tracesFailure.getData().get("series");
        assertThat(failureSeries).hasSize(15);
        assertThat(failureSeries.get(0).get("error_rate")).isNull();
    }

    @Test
    @DisplayName("非窗口 TraceStore（仅 fetch）按未配置分档，固定空桶")
    void traceStoreWithoutWindowCapabilityIsNotConfigured() {
        TraceStore plain = mock(TraceStore.class);
        OpsObservabilityController plainController = new OpsObservabilityController(
                new OpsObservabilityService(new OpsObservabilityRepository(null, new ObjectMapper()),
                        plain, null, "dev", 2000));
        CommonResult<Map<String, Object>> result = plainController.serviceMetrics("mall-gateway", "15m", null);
        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(result)).containsEntry("code", "ZIPKIN_NOT_CONFIGURED").containsEntry("retryable", false);
    }

    @Test
    @DisplayName("成功路径：固定桶/others/依赖与 T-P1 同源；空桶 null；无敏感 tag")
    void successPathMatchesT1EdgesAndExcludesSensitiveTags() throws Exception {
        TraceWindowStore.WindowTrace trace = new TraceWindowStore.WindowTrace("trace-1", List.of(
                span("gw1", null, "mall-gateway", "2026-12-17T12:15:00Z", 10_000L,
                        Map.of("authorization", "Bearer SENTINEL-TOKEN", "token", "SENTINEL-SECRET")),
                span("po1", "gw1", "mall-portal", "2026-12-17T12:15:30Z", 20_000L, Map.of("error", "true")),
                span("gw2", null, "mall-gateway", "2026-12-17T12:16:00Z", 30_000L, Map.of()),
                span("po2", "gw2", "mall-portal", "2026-12-17T12:16:10Z", 40_000L, Map.of())));
        when(store.services()).thenReturn(TraceWindowStore.ServiceList.ok(
                List.of("mall-portal", "mall-gateway")));
        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(trace), false));
        when(store.tracesByService(eq("mall-portal"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(trace), false));

        CommonResult<Map<String, Object>> result = controller.serviceMetrics("mall-gateway", "15m", null);
        assertThat(result.getCode()).isEqualTo(200);
        Map<String, Object> data = result.getData();
        assertThat(data.get("schema_version")).isEqualTo("v1");
        assertThat(data.get("service")).isEqualTo("mall-gateway");
        assertThat(data.get("window")).isEqualTo("15m");
        assertThat(data.get("env")).isEqualTo("dev");
        assertThat(data.get("step_seconds")).isEqualTo(60);
        assertThat(data.get("source")).isEqualTo("zipkin");
        assertThat(data.get("partial")).isEqualTo(false);
        assertThat(data.get("errors")).isEqualTo(List.of());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> series = (List<Map<String, Object>>) data.get("series");
        assertThat(series).hasSize(15);
        assertThat(series.get(0).keySet()).containsExactly("bucket_start", "requests", "error_count",
                "error_rate", "p50_ms", "p90_ms", "p99_ms");
        assertThat(series.get(0)).containsEntry("bucket_start", "2026-12-17T12:15:00Z")
                .containsEntry("requests", 1L).containsEntry("error_count", 0L)
                .containsEntry("error_rate", 0.0).containsEntry("p50_ms", 10.0)
                .containsEntry("p90_ms", 10.0).containsEntry("p99_ms", 10.0);
        assertThat(series.get(1)).containsEntry("bucket_start", "2026-12-17T12:16:00Z")
                .containsEntry("requests", 1L).containsEntry("error_count", 0L)
                .containsEntry("error_rate", 0.0).containsEntry("p50_ms", 30.0);
        for (int i = 2; i < 15; i++) {
            assertThat(series.get(i).get("requests")).as("bucket " + i).isEqualTo(0L);
            assertThat(series.get(i).get("error_count")).as("bucket " + i).isEqualTo(0L);
            assertThat(series.get(i).get("error_rate")).as("bucket " + i).isNull();
            assertThat(series.get(i).get("p50_ms")).as("bucket " + i).isNull();
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> others = (List<Map<String, Object>>) data.get("others_series");
        assertThat(others).hasSize(15);
        assertThat(others.get(0)).containsEntry("bucket_start", "2026-12-17T12:15:00Z")
                .containsEntry("requests", 1L).containsEntry("error_count", 1L)
                .containsEntry("error_rate", 1.0).containsEntry("p50_ms", 20.0);
        assertThat(others.get(1)).containsEntry("requests", 1L).containsEntry("error_count", 0L)
                .containsEntry("error_rate", 0.0).containsEntry("p50_ms", 40.0);
        assertThat(others.get(2).get("requests")).isEqualTo(0L);
        assertThat(others.get(2).get("error_rate")).isNull();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> dependencies = (List<Map<String, Object>>) data.get("dependencies");
        assertThat(dependencies).hasSize(1);
        Map<String, Object> dependency = dependencies.get(0);
        assertThat(dependency.keySet()).containsExactly("service", "calls", "error_count",
                "error_rate", "p50_ms", "p95_ms");
        assertThat(dependency).containsEntry("service", "mall-portal")
                .containsEntry("calls", 2L).containsEntry("error_count", 1L)
                .containsEntry("error_rate", 0.5).containsEntry("p50_ms", 20.0)
                .containsEntry("p95_ms", 40.0);

        @SuppressWarnings("unchecked")
        Map<String, Object> coverage = (Map<String, Object>) data.get("coverage");
        assertThat(coverage.keySet()).containsExactly("trace_limit", "traces_scanned", "truncated",
                "metric_basis", "warnings");
        assertThat(coverage).containsEntry("trace_limit", 2000)
                .containsEntry("traces_scanned", 1)
                .containsEntry("truncated", false)
                .containsEntry("metric_basis", "span_count")
                .containsEntry("warnings", List.of());

        // 与 T-P1 同源：同一夹具下 dependencies 与 service-map 的 gateway 出边逐字段一致
        CommonResult<Map<String, Object>> mapResult = controller.serviceMap("15m", null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> edges = (List<Map<String, Object>>) mapResult.getData().get("edges");
        Map<String, Object> gatewayEdge = edges.stream()
                .filter(e -> "mall-gateway".equals(e.get("source")) && "mall-portal".equals(e.get("target")))
                .findFirst().orElseThrow();
        assertThat(dependency.get("calls")).isEqualTo(gatewayEdge.get("calls"));
        assertThat(dependency.get("error_count")).isEqualTo(gatewayEdge.get("error_count"));
        assertThat(dependency.get("error_rate")).isEqualTo(gatewayEdge.get("error_rate"));
        assertThat(dependency.get("p50_ms")).isEqualTo(gatewayEdge.get("p50_ms"));
        assertThat(dependency.get("p95_ms")).isEqualTo(gatewayEdge.get("p95_ms"));

        String serialized = JSON.writeValueAsString(data);
        assertThat(serialized)
                .doesNotContain("SENTINEL-TOKEN")
                .doesNotContain("SENTINEL-SECRET")
                .doesNotContain("authorization")
                .doesNotContain("Bearer")
                .doesNotContain("\"tags\"");
    }

    @Test
    @DisplayName("达到 trace 预算 ⇒ coverage.truncated=true + TRACE_LIMIT_REACHED + partial=true，后续服务不再拉取")
    void traceBudgetTruncation() {
        StubTraceStore limitedStore = mock(StubTraceStore.class);
        OpsObservabilityController limitedController =
                new OpsObservabilityController(newService(limitedStore, "dev", 1));
        TraceWindowStore.WindowTrace trace = new TraceWindowStore.WindowTrace("trace-1", List.of(
                span("gw1", null, "mall-gateway", "2026-12-17T12:15:00Z", 10_000L, Map.of())));
        when(limitedStore.services()).thenReturn(TraceWindowStore.ServiceList.ok(
                List.of("mall-gateway", "mall-portal")));
        when(limitedStore.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(trace), false));

        CommonResult<Map<String, Object>> result = limitedController.serviceMetrics("mall-gateway", "15m", null);

        Map<String, Object> data = result.getData();
        assertThat(data.get("partial")).isEqualTo(true);
        assertThat(data.get("errors")).isEqualTo(List.of());
        @SuppressWarnings("unchecked")
        Map<String, Object> coverage = (Map<String, Object>) data.get("coverage");
        assertThat(coverage).containsEntry("trace_limit", 1)
                .containsEntry("traces_scanned", 1)
                .containsEntry("truncated", true)
                .containsEntry("warnings", List.of("TRACE_LIMIT_REACHED"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> series = (List<Map<String, Object>>) data.get("series");
        assertThat(series.get(0).get("requests")).isEqualTo(1L);
        verify(limitedStore, never()).tracesByService(eq("mall-portal"), anyLong(), anyLong(), anyInt());
    }

    @Test
    @DisplayName("mall.ops.enabled 门控与 /ops/observability/service-metrics GET 映射在位")
    void controllerIsGatedAndMappedUnderObservability() throws Exception {
        ConditionalOnProperty gate = OpsObservabilityController.class.getAnnotation(ConditionalOnProperty.class);
        assertThat(gate).isNotNull();
        assertThat(gate.name()).containsExactly("mall.ops.enabled");
        assertThat(gate.havingValue()).isEqualTo("true");

        RequestMapping classMapping = OpsObservabilityController.class.getAnnotation(RequestMapping.class);
        assertThat(classMapping).isNotNull();
        assertThat(classMapping.value()).containsExactly("/ops/observability");

        Method method = OpsObservabilityController.class.getDeclaredMethod(
                "serviceMetrics", String.class, String.class, String.class);
        RequestMapping methodMapping = method.getAnnotation(RequestMapping.class);
        assertThat(methodMapping).isNotNull();
        assertThat(methodMapping.value()).containsExactly("/service-metrics");
        assertThat(methodMapping.method()).containsExactly(RequestMethod.GET);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstError(CommonResult<Map<String, Object>> result) {
        List<Map<String, Object>> errors = (List<Map<String, Object>>) result.getData().get("errors");
        assertThat(errors).hasSize(1);
        return errors.get(0);
    }
}
