package com.dev.mall.admin.ops.observability;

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
import org.mockito.ArgumentCaptor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * T-P1 服务级拓扑读口（控制器 + 业务层，不连真 Zipkin、不连库）：
 * <ol>
 *   <li>window 四档合法、缺省 15m；2h/abc ⇒ 400 SERVICE_MAP_WINDOW_INVALID；env 与配置不符 ⇒ 400 SERVICE_MAP_ENV_INVALID；</li>
 *   <li>Zipkin 未配置/超时/坏响应 ⇒ 200 + partial=true + 固定 errors + 空图，不抛 500；</li>
 *   <li>成功路径只输出真实节点/边与 coverage；无敏感 tag/凭据；无有效耗时样本不补 0；</li>
 *   <li>达到 trace 预算 ⇒ coverage.truncated=true + warnings TRACE_LIMIT_REACHED + partial=true；</li>
 *   <li>mall.ops.enabled 门控与 /ops/observability 路由（后台登录守卫沿用 /ops/** 拦截）。</li>
 * </ol>
 */
@DisplayName("T-P1 服务级拓扑读口")
class OpsServiceMapControllerTest {

    /** 同时具备单 trace 与窗口读能力的测试替身。 */
    private interface StubTraceStore extends TraceStore, TraceWindowStore {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private StubTraceStore store;
    private OpsObservabilityService service;
    private OpsObservabilityController controller;

    @BeforeEach
    void setUp() {
        store = mock(StubTraceStore.class);
        service = new OpsObservabilityService(
                new OpsObservabilityRepository(null, new ObjectMapper()), store, null, "dev", 2000);
        controller = new OpsObservabilityController(service);
    }

    private static TraceStore.SpanView span(String id, String parentId, String service, long durationUs,
                                           Map<String, String> tags) {
        return new TraceStore.SpanView(id, parentId, service, "op", "2026-12-17T00:00:00Z",
                durationUs, "SERVER", tags);
    }

    @Test
    @DisplayName("window 四档合法且 lookback 正确；缺省 15m；2h/abc ⇒ 400 SERVICE_MAP_WINDOW_INVALID")
    void windowValidationAndLookbacks() {
        when(store.services()).thenReturn(TraceWindowStore.ServiceList.ok(List.of("mall-gateway")));
        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(), false));

        CommonResult<Map<String, Object>> defaultWindow = controller.serviceMap(null, null);
        assertThat(defaultWindow.getCode()).isEqualTo(200);
        assertThat(defaultWindow.getData().get("window")).isEqualTo("15m");
        assertThat(defaultWindow.getData().get("env")).isEqualTo("dev");
        assertThat(defaultWindow.getData().get("source")).isEqualTo("zipkin");
        assertThat(defaultWindow.getData().get("partial")).isEqualTo(false);
        assertThat(defaultWindow.getData().get("nodes")).isEqualTo(List.of());
        assertThat(defaultWindow.getData().get("edges")).isEqualTo(List.of());

        for (String window : List.of("15m", "1h", "6h", "24h")) {
            CommonResult<Map<String, Object>> result = controller.serviceMap(window, null);
            assertThat(result.getCode()).as(window).isEqualTo(200);
            assertThat(result.getData().get("window")).as(window).isEqualTo(window);
        }
        ArgumentCaptor<Long> lookbacks = ArgumentCaptor.forClass(Long.class);
        verify(store, times(5)).tracesByService(eq("mall-gateway"), anyLong(), lookbacks.capture(), anyInt());
        assertThat(lookbacks.getAllValues()).containsExactly(
                900_000L, 900_000L, 3_600_000L, 21_600_000L, 86_400_000L);

        StubTraceStore untouched = mock(StubTraceStore.class);
        OpsObservabilityController strictController = new OpsObservabilityController(
                new OpsObservabilityService(new OpsObservabilityRepository(null, new ObjectMapper()),
                        untouched, null, "dev", 2000));
        for (String invalid : List.of("2h", "abc", "15M")) {
            CommonResult<Map<String, Object>> result = strictController.serviceMap(invalid, null);
            assertThat(result.getCode()).as(invalid).isEqualTo(400);
            assertThat(result.getMessage()).as(invalid).isEqualTo("SERVICE_MAP_WINDOW_INVALID");
        }
        verifyNoInteractions(untouched);
    }

    @Test
    @DisplayName("env 与当前配置不一致 ⇒ 400 SERVICE_MAP_ENV_INVALID；一致/缺省接受")
    void envValidation() {
        when(store.services()).thenReturn(TraceWindowStore.ServiceList.ok(List.of()));
        CommonResult<Map<String, Object>> mismatch = controller.serviceMap("15m", "prod");
        assertThat(mismatch.getCode()).isEqualTo(400);
        assertThat(mismatch.getMessage()).isEqualTo("SERVICE_MAP_ENV_INVALID");

        CommonResult<Map<String, Object>> match = controller.serviceMap("15m", "dev");
        assertThat(match.getCode()).isEqualTo(200);
        assertThat(match.getData().get("env")).isEqualTo("dev");

        StubTraceStore stagingStore = mock(StubTraceStore.class);
        when(stagingStore.services()).thenReturn(TraceWindowStore.ServiceList.ok(List.of()));
        OpsObservabilityController stagingController = new OpsObservabilityController(
                new OpsObservabilityService(new OpsObservabilityRepository(null, new ObjectMapper()),
                        stagingStore, null, "staging", 2000));
        assertThat(stagingController.serviceMap("15m", "dev").getMessage()).isEqualTo("SERVICE_MAP_ENV_INVALID");
        assertThat(stagingController.serviceMap("15m", "staging").getCode()).isEqualTo(200);
        assertThat(stagingController.serviceMap("15m", null).getData().get("env")).isEqualTo("staging");
    }

    @Test
    @DisplayName("Zipkin 未配置/超时/坏响应 ⇒ 200 + partial=true + 固定 errors + 空图")
    void zipkinFailureModesArePartialNot500() {
        when(store.services()).thenReturn(TraceWindowStore.ServiceList.failure(
                TraceStore.Status.NOT_CONFIGURED, "ZIPKIN_NOT_CONFIGURED"));
        CommonResult<Map<String, Object>> notConfigured = controller.serviceMap("15m", null);
        assertThat(notConfigured.getCode()).isEqualTo(200);
        assertThat(notConfigured.getData().get("partial")).isEqualTo(true);
        assertThat(notConfigured.getData().get("nodes")).isEqualTo(List.of());
        assertThat(notConfigured.getData().get("edges")).isEqualTo(List.of());
        Map<String, Object> notConfiguredError = firstError(notConfigured);
        assertThat(notConfiguredError).containsEntry("source", "zipkin")
                .containsEntry("code", "ZIPKIN_NOT_CONFIGURED").containsEntry("retryable", false);
        @SuppressWarnings("unchecked")
        Map<String, Object> coverage = (Map<String, Object>) notConfigured.getData().get("coverage");
        assertThat(coverage).containsEntry("trace_limit", 2000)
                .containsEntry("traces_scanned", 0)
                .containsEntry("truncated", false)
                .containsEntry("metric_basis", "span_count")
                .containsEntry("services_seen", List.of())
                .containsEntry("warnings", List.of());

        when(store.services()).thenReturn(TraceWindowStore.ServiceList.failure(
                TraceStore.Status.UNAVAILABLE, "ZIPKIN_TIMEOUT"));
        CommonResult<Map<String, Object>> timeout = controller.serviceMap("15m", null);
        assertThat(timeout.getCode()).isEqualTo(200);
        assertThat(timeout.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(timeout)).containsEntry("code", "ZIPKIN_TIMEOUT").containsEntry("retryable", true);
        assertThat(timeout.getData().get("nodes")).isEqualTo(List.of());

        when(store.services()).thenReturn(TraceWindowStore.ServiceList.failure(
                TraceStore.Status.UNAVAILABLE, "ZIPKIN_BAD_BODY"));
        CommonResult<Map<String, Object>> badBody = controller.serviceMap("15m", null);
        assertThat(badBody.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(badBody)).containsEntry("code", "ZIPKIN_BAD_BODY").containsEntry("retryable", true);
        assertThat(badBody.getData().get("edges")).isEqualTo(List.of());

        when(store.services()).thenReturn(TraceWindowStore.ServiceList.ok(List.of("mall-gateway")));
        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.failure(
                        TraceStore.Status.UNAVAILABLE, "ZIPKIN_TIMEOUT"));
        CommonResult<Map<String, Object>> tracesTimeout = controller.serviceMap("15m", null);
        assertThat(tracesTimeout.getCode()).isEqualTo(200);
        assertThat(tracesTimeout.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(tracesTimeout)).containsEntry("code", "ZIPKIN_TIMEOUT").containsEntry("retryable", true);
        assertThat(tracesTimeout.getData().get("nodes")).isEqualTo(List.of());
        assertThat(tracesTimeout.getData().get("edges")).isEqualTo(List.of());

        StubTraceStore plainStore = mock(StubTraceStore.class);
        when(plainStore.services()).thenReturn(null);
        OpsObservabilityController nullResultController = new OpsObservabilityController(
                new OpsObservabilityService(new OpsObservabilityRepository(null, new ObjectMapper()),
                        plainStore, null, "dev", 2000));
        CommonResult<Map<String, Object>> nullResult = nullResultController.serviceMap("15m", null);
        assertThat(nullResult.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(nullResult)).containsEntry("code", "ZIPKIN_UNAVAILABLE").containsEntry("retryable", true);
    }

    @Test
    @DisplayName("非窗口 TraceStore（仅 fetch）按未配置分档，不抛异常")
    void traceStoreWithoutWindowCapabilityIsNotConfigured() {
        TraceStore plain = mock(TraceStore.class);
        OpsObservabilityController plainController = new OpsObservabilityController(
                new OpsObservabilityService(new OpsObservabilityRepository(null, new ObjectMapper()),
                        plain, null, "dev", 2000));
        CommonResult<Map<String, Object>> result = plainController.serviceMap("15m", null);
        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(result)).containsEntry("code", "ZIPKIN_NOT_CONFIGURED").containsEntry("retryable", false);
        assertThat(result.getData().get("nodes")).isEqualTo(List.of());
    }

    @Test
    @DisplayName("成功路径：真实节点/边指标、coverage 形状、无敏感 tag、无有效耗时样本不补 0")
    void successPathBuildsMetricsWithoutSensitiveTagsOrFakeZeroLatency() throws Exception {
        TraceWindowStore.WindowTrace trace = new TraceWindowStore.WindowTrace("trace-1", List.of(
                span("gw1", null, "mall-gateway", 10_000L, Map.of(
                        "authorization", "Bearer SENTINEL-TOKEN", "token", "SENTINEL-SECRET")),
                span("po1", "gw1", "mall-portal", 0L, Map.of("error", "true"))));
        when(store.services()).thenReturn(TraceWindowStore.ServiceList.ok(
                List.of("mall-portal", "mall-gateway", "mall-gateway")));
        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(trace), false));
        when(store.tracesByService(eq("mall-portal"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(trace), false));

        CommonResult<Map<String, Object>> result = controller.serviceMap("15m", null);

        assertThat(result.getCode()).isEqualTo(200);
        Map<String, Object> data = result.getData();
        assertThat(data.get("partial")).isEqualTo(false);
        assertThat(data.get("window")).isEqualTo("15m");
        assertThat(data.get("env")).isEqualTo("dev");
        assertThat(data.get("source")).isEqualTo("zipkin");
        assertThat(data.get("schema_version")).isEqualTo("v1");
        assertThat(data.get("errors")).isEqualTo(List.of());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) data.get("nodes");
        assertThat(nodes).hasSize(2);
        Map<String, Object> gateway = nodes.get(0);
        assertThat(gateway.keySet()).containsExactly("service", "span_count", "error_count",
                "error_rate", "p50_ms", "p90_ms", "p99_ms");
        assertThat(gateway).containsEntry("service", "mall-gateway")
                .containsEntry("span_count", 1L).containsEntry("error_count", 0L)
                .containsEntry("error_rate", 0.0).containsEntry("p50_ms", 10.0);
        Map<String, Object> portal = nodes.get(1);
        assertThat(portal).containsEntry("service", "mall-portal")
                .containsEntry("span_count", 1L).containsEntry("error_count", 1L)
                .containsEntry("error_rate", 1.0);
        assertThat(portal.get("p50_ms")).isNull();
        assertThat(portal.get("p90_ms")).isNull();
        assertThat(portal.get("p99_ms")).isNull();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> edges = (List<Map<String, Object>>) data.get("edges");
        assertThat(edges).hasSize(1);
        Map<String, Object> edge = edges.get(0);
        assertThat(edge.keySet()).containsExactly("source", "target", "calls", "error_count",
                "error_rate", "p50_ms", "p95_ms");
        assertThat(edge).containsEntry("source", "mall-gateway").containsEntry("target", "mall-portal")
                .containsEntry("calls", 1L).containsEntry("error_count", 1L).containsEntry("error_rate", 1.0);
        assertThat(edge.get("p50_ms")).isNull();

        @SuppressWarnings("unchecked")
        Map<String, Object> coverage = (Map<String, Object>) data.get("coverage");
        assertThat(coverage.keySet()).containsExactly("trace_limit", "traces_scanned", "truncated",
                "services_seen", "metric_basis", "warnings");
        assertThat(coverage).containsEntry("trace_limit", 2000)
                .containsEntry("traces_scanned", 1)
                .containsEntry("truncated", false)
                .containsEntry("services_seen", List.of("mall-gateway", "mall-portal"))
                .containsEntry("metric_basis", "span_count")
                .containsEntry("warnings", List.of());

        String serialized = JSON.writeValueAsString(data);
        assertThat(serialized)
                .doesNotContain("SENTINEL-TOKEN")
                .doesNotContain("SENTINEL-SECRET")
                .doesNotContain("authorization")
                .doesNotContain("Bearer")
                .doesNotContain("\"tags\"");
    }

    @Test
    @DisplayName("达到 trace 预算 ⇒ truncated=true + TRACE_LIMIT_REACHED + partial=true，且后续服务不再拉取")
    void traceBudgetTruncation() {
        OpsObservabilityService limitedService = new OpsObservabilityService(
                new OpsObservabilityRepository(null, new ObjectMapper()), store, null, "dev", 1);
        OpsObservabilityController limitedController = new OpsObservabilityController(limitedService);
        TraceWindowStore.WindowTrace trace = new TraceWindowStore.WindowTrace("trace-1", List.of(
                span("gw1", null, "mall-gateway", 10_000L, Map.of())));
        when(store.services()).thenReturn(TraceWindowStore.ServiceList.ok(
                List.of("mall-gateway", "mall-portal")));
        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt()))
                .thenReturn(TraceWindowStore.TraceWindowFetch.ok(List.of(trace), false));

        CommonResult<Map<String, Object>> result = limitedController.serviceMap("15m", null);

        Map<String, Object> data = result.getData();
        assertThat(data.get("partial")).isEqualTo(true);
        assertThat(data.get("errors")).isEqualTo(List.of());
        @SuppressWarnings("unchecked")
        Map<String, Object> coverage = (Map<String, Object>) data.get("coverage");
        assertThat(coverage).containsEntry("trace_limit", 1)
                .containsEntry("traces_scanned", 1)
                .containsEntry("truncated", true)
                .containsEntry("warnings", List.of("TRACE_LIMIT_REACHED"));
        verify(store, never()).tracesByService(eq("mall-portal"), anyLong(), anyLong(), anyInt());
    }

    @Test
    @DisplayName("trace-limit 配置夹取：0/负数回退 2000，超上限夹到 5000")
    void traceLimitClamp() {
        StubTraceStore upperStore = mock(StubTraceStore.class);
        when(upperStore.services()).thenReturn(TraceWindowStore.ServiceList.ok(List.of()));
        OpsObservabilityController upper = new OpsObservabilityController(
                new OpsObservabilityService(new OpsObservabilityRepository(null, new ObjectMapper()),
                        upperStore, null, "dev", 99_999));
        @SuppressWarnings("unchecked")
        Map<String, Object> upperCoverage = (Map<String, Object>)
                upper.serviceMap("15m", null).getData().get("coverage");
        assertThat(upperCoverage).containsEntry("trace_limit", 5000);

        StubTraceStore zeroStore = mock(StubTraceStore.class);
        when(zeroStore.services()).thenReturn(TraceWindowStore.ServiceList.ok(List.of()));
        OpsObservabilityController zero = new OpsObservabilityController(
                new OpsObservabilityService(new OpsObservabilityRepository(null, new ObjectMapper()),
                        zeroStore, null, "dev", 0));
        @SuppressWarnings("unchecked")
        Map<String, Object> zeroCoverage = (Map<String, Object>)
                zero.serviceMap("15m", null).getData().get("coverage");
        assertThat(zeroCoverage).containsEntry("trace_limit", 2000);
    }

    @Test
    @DisplayName("mall.ops.enabled 门控与 /ops/observability/service-map GET 映射在位")
    void controllerIsGatedAndMappedUnderObservability() throws Exception {
        ConditionalOnProperty gate = OpsObservabilityController.class.getAnnotation(ConditionalOnProperty.class);
        assertThat(gate).isNotNull();
        assertThat(gate.name()).containsExactly("mall.ops.enabled");
        assertThat(gate.havingValue()).isEqualTo("true");

        RequestMapping classMapping = OpsObservabilityController.class.getAnnotation(RequestMapping.class);
        assertThat(classMapping).isNotNull();
        assertThat(classMapping.value()).containsExactly("/ops/observability");

        Method method = OpsObservabilityController.class.getDeclaredMethod(
                "serviceMap", String.class, String.class);
        RequestMapping methodMapping = method.getAnnotation(RequestMapping.class);
        assertThat(methodMapping).isNotNull();
        assertThat(methodMapping.value()).containsExactly("/service-map");
        assertThat(methodMapping.method()).containsExactly(RequestMethod.GET);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstError(CommonResult<Map<String, Object>> result) {
        List<Map<String, Object>> errors = (List<Map<String, Object>>) result.getData().get("errors");
        assertThat(errors).hasSize(1);
        return errors.get(0);
    }
}
