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
 * Z-P4 按服务最近样本链路读口（控制器 + 业务层，不连真 Zipkin、不连库）：
 * <ol>
 *   <li>service/window/limit 参数校验与固定 400 错误码；缺省 window=15m、limit=10；</li>
 *   <li>Zipkin 未配置/超时/坏响应 ⇒ 200 + partial=true + 固定 errors + 空 traces，不抛 500；</li>
 *   <li>成功路径只输出白名单摘要字段与 coverage；按最近优先排序并应用 limit；无敏感 tag/凭据；</li>
 *   <li>无数据如实空态；达到 trace 预算 ⇒ truncated=true + TRACE_LIMIT_REACHED + partial=true；</li>
 *   <li>mall.ops.enabled 门控与 /ops/observability/service-traces GET 映射在位。</li>
 * </ol>
 */
@DisplayName("Z-P4 按服务最近样本链路读口")
class OpsServiceTracesControllerTest {

    /** 同时具备单 trace 与窗口读能力的测试替身。 */
    private interface StubTraceStore extends TraceStore, TraceWindowStore {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private StubTraceStore store;
    private OpsObservabilityController controller;

    @BeforeEach
    void setUp() {
        store = mock(StubTraceStore.class);
        OpsObservabilityService service = new OpsObservabilityService(
                new OpsObservabilityRepository(null, new ObjectMapper()), store, null, "dev", 2000);
        controller = new OpsObservabilityController(service);
    }

    private static TraceStore.SpanView span(String id, String parentId, String service, String operation,
                                           String startAt, long durationUs, Map<String, String> tags) {
        return new TraceStore.SpanView(id, parentId, service, operation, startAt, durationUs, "SERVER", tags);
    }

    private static TraceWindowStore.WindowTrace trace(String traceId, TraceStore.SpanView... spans) {
        return new TraceWindowStore.WindowTrace(traceId, List.of(spans));
    }

    private void stubFetch(TraceWindowStore.TraceWindowFetch fetch) {
        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt())).thenReturn(fetch);
    }

    @Test
    @DisplayName("service/window/limit 参数校验：非法值 400 固定码且不访问 Zipkin；缺省 15m/10")
    void validatesParameters() {
        StubTraceStore untouched = mock(StubTraceStore.class);
        OpsObservabilityController strict = new OpsObservabilityController(
                new OpsObservabilityService(new OpsObservabilityRepository(null, new ObjectMapper()),
                        untouched, null, "dev", 2000));
        for (String invalidService : new String[]{null, "", "   ", "s".repeat(65)}) {
            CommonResult<Map<String, Object>> result = strict.serviceTraces(invalidService, null, null);
            assertThat(result.getCode()).as(String.valueOf(invalidService)).isEqualTo(400);
            assertThat(result.getMessage()).as(String.valueOf(invalidService))
                    .isEqualTo("SERVICE_TRACES_SERVICE_INVALID");
        }
        for (String invalidWindow : List.of("2h", "abc", "15M")) {
            CommonResult<Map<String, Object>> result = strict.serviceTraces("mall-gateway", invalidWindow, null);
            assertThat(result.getCode()).as(invalidWindow).isEqualTo(400);
            assertThat(result.getMessage()).as(invalidWindow).isEqualTo("SERVICE_TRACES_WINDOW_INVALID");
        }
        for (String invalidLimit : List.of("0", "-1", "51", "abc", "1.5")) {
            CommonResult<Map<String, Object>> result = strict.serviceTraces("mall-gateway", null, invalidLimit);
            assertThat(result.getCode()).as(invalidLimit).isEqualTo(400);
            assertThat(result.getMessage()).as(invalidLimit).isEqualTo("SERVICE_TRACES_LIMIT_INVALID");
        }
        verifyNoInteractions(untouched);

        stubFetch(TraceWindowStore.TraceWindowFetch.ok(List.of(), false));
        CommonResult<Map<String, Object>> defaults = controller.serviceTraces("  mall-gateway  ", null, null);
        assertThat(defaults.getCode()).isEqualTo(200);
        assertThat(defaults.getData().get("service")).isEqualTo("mall-gateway");
        assertThat(defaults.getData().get("window")).isEqualTo("15m");
        assertThat(defaults.getData().get("limit")).isEqualTo(10);
        assertThat(defaults.getData().get("env")).isEqualTo("dev");
        assertThat(defaults.getData().get("source")).isEqualTo("zipkin");
        verify(store, never()).services();
        verify(store).tracesByService(eq("mall-gateway"), anyLong(), eq(900_000L), eq(2000));

        CommonResult<Map<String, Object>> explicit = controller.serviceTraces("mall-gateway", "1h", "5");
        assertThat(explicit.getCode()).isEqualTo(200);
        assertThat(explicit.getData().get("limit")).isEqualTo(5);
        assertThat(explicit.getData().get("window")).isEqualTo("1h");
    }

    @Test
    @DisplayName("window 四档 lookback 与固定 15/12/24/24 桶同源：15m/1h/6h/24h")
    void windowLookbacksMatchServiceMap() {
        stubFetch(TraceWindowStore.TraceWindowFetch.ok(List.of(), false));
        for (String window : List.of("15m", "1h", "6h", "24h")) {
            CommonResult<Map<String, Object>> result = controller.serviceTraces("mall-gateway", window, "3");
            assertThat(result.getCode()).as(window).isEqualTo(200);
            assertThat(result.getData().get("window")).as(window).isEqualTo(window);
        }
        ArgumentCaptor<Long> lookbacks = ArgumentCaptor.forClass(Long.class);
        verify(store, times(4)).tracesByService(eq("mall-gateway"), anyLong(), lookbacks.capture(), eq(2000));
        assertThat(lookbacks.getAllValues()).containsExactly(
                900_000L, 3_600_000L, 21_600_000L, 86_400_000L);
    }

    @Test
    @DisplayName("成功路径：最近优先排序、摘要字段白名单、coverage 形状、无敏感 tag/凭据")
    void successPathReturnsWhitelistedSummaries() throws Exception {
        TraceWindowStore.WindowTrace older = trace("trace-old",
                span("gw-old", null, "mall-gateway", "GET /order/list", "2026-12-20T10:00:00Z", 100_000L,
                        Map.of("authorization", "Bearer SENTINEL-TOKEN", "token", "SENTINEL-SECRET")),
                span("po-old", "gw-old", "mall-portal", "SELECT trade_order",
                        "2026-12-20T10:00:00.010Z", 20_000L, Map.of()));
        TraceWindowStore.WindowTrace newer = trace("trace-new",
                span("gw-new", null, "mall-gateway", "POST /order/create?token=SENTINEL-TOKEN",
                        "2026-12-20T11:00:00Z", 200_000L, Map.of("error", "true")),
                span("po-new", "gw-new", "mall-portal", "INSERT trade_order",
                        "2026-12-20T11:00:00.050Z", 300_000L, Map.of()));
        stubFetch(TraceWindowStore.TraceWindowFetch.ok(List.of(older, newer), false));

        CommonResult<Map<String, Object>> result = controller.serviceTraces("mall-gateway", "15m", "10");

        assertThat(result.getCode()).isEqualTo(200);
        Map<String, Object> data = result.getData();
        assertThat(data.get("partial")).isEqualTo(false);
        assertThat(data.get("errors")).isEqualTo(List.of());
        assertThat(data.get("schema_version")).isEqualTo("v1");
        assertThat(data.get("service")).isEqualTo("mall-gateway");
        assertThat(data.get("window")).isEqualTo("15m");
        assertThat(data.get("limit")).isEqualTo(10);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> traces = (List<Map<String, Object>>) data.get("traces");
        assertThat(traces).hasSize(2);
        Map<String, Object> first = traces.get(0);
        assertThat(first.keySet()).containsExactly(
                "trace_id", "entry_operation", "start_at", "duration_us", "error", "span_count");
        assertThat(first).containsEntry("trace_id", "trace-new")
                .containsEntry("entry_operation", "POST /order/create")
                .containsEntry("start_at", "2026-12-20T11:00:00Z")
                .containsEntry("duration_us", 350_000L)
                .containsEntry("error", true)
                .containsEntry("span_count", 2);
        Map<String, Object> second = traces.get(1);
        assertThat(second).containsEntry("trace_id", "trace-old")
                .containsEntry("entry_operation", "GET /order/list")
                .containsEntry("duration_us", 100_000L)
                .containsEntry("error", false);

        @SuppressWarnings("unchecked")
        Map<String, Object> coverage = (Map<String, Object>) data.get("coverage");
        assertThat(coverage.keySet()).containsExactly("trace_limit", "traces_scanned", "truncated",
                "services_seen", "metric_basis", "warnings");
        assertThat(coverage).containsEntry("trace_limit", 2000)
                .containsEntry("traces_scanned", 2)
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
    @DisplayName("无数据如实空态：200 + traces=[] + partial=false + traces_scanned=0")
    void emptyDataIsHonestEmptyState() {
        stubFetch(TraceWindowStore.TraceWindowFetch.ok(List.of(), false));

        CommonResult<Map<String, Object>> result = controller.serviceTraces("mall-gateway", "15m", "10");

        assertThat(result.getCode()).isEqualTo(200);
        Map<String, Object> data = result.getData();
        assertThat(data.get("partial")).isEqualTo(false);
        assertThat(data.get("errors")).isEqualTo(List.of());
        assertThat(data.get("traces")).isEqualTo(List.of());
        @SuppressWarnings("unchecked")
        Map<String, Object> coverage = (Map<String, Object>) data.get("coverage");
        assertThat(coverage).containsEntry("trace_limit", 2000)
                .containsEntry("traces_scanned", 0)
                .containsEntry("truncated", false)
                .containsEntry("services_seen", List.of())
                .containsEntry("warnings", List.of());
    }

    @Test
    @DisplayName("limit 在排序后截取，不影响 traces_scanned 与截断判定")
    void limitCutsOutputAfterSorting() {
        TraceWindowStore.WindowTrace t1 = trace("trace-1",
                span("s1", null, "mall-gateway", "op-1", "2026-12-20T12:00:00Z", 10_000L, Map.of()));
        TraceWindowStore.WindowTrace t2 = trace("trace-2",
                span("s2", null, "mall-gateway", "op-2", "2026-12-20T12:01:00Z", 10_000L, Map.of()));
        TraceWindowStore.WindowTrace t3 = trace("trace-3",
                span("s3", null, "mall-gateway", "op-3", "2026-12-20T12:02:00Z", 10_000L, Map.of()));
        stubFetch(TraceWindowStore.TraceWindowFetch.ok(List.of(t1, t2, t3), false));

        CommonResult<Map<String, Object>> result = controller.serviceTraces("mall-gateway", "15m", "2");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> traces = (List<Map<String, Object>>) result.getData().get("traces");
        assertThat(traces).hasSize(2);
        assertThat(traces).extracting(row -> row.get("trace_id")).containsExactly("trace-3", "trace-2");
        assertThat(result.getData().get("partial")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        Map<String, Object> coverage = (Map<String, Object>) result.getData().get("coverage");
        assertThat(coverage).containsEntry("traces_scanned", 3).containsEntry("truncated", false);
    }

    @Test
    @DisplayName("达到 trace 预算 ⇒ truncated=true + TRACE_LIMIT_REACHED + partial=true（errors 为空）")
    void traceBudgetTruncation() {
        OpsObservabilityService limitedService = new OpsObservabilityService(
                new OpsObservabilityRepository(null, new ObjectMapper()), store, null, "dev", 1);
        OpsObservabilityController limited = new OpsObservabilityController(limitedService);
        TraceWindowStore.WindowTrace trace = trace("trace-1",
                span("gw1", null, "mall-gateway", "GET /order/detail", "2026-12-20T12:00:00Z", 10_000L, Map.of()));
        stubFetch(TraceWindowStore.TraceWindowFetch.ok(List.of(trace), false));

        CommonResult<Map<String, Object>> result = limited.serviceTraces("mall-gateway", "15m", "10");

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData().get("partial")).isEqualTo(true);
        assertThat(result.getData().get("errors")).isEqualTo(List.of());
        @SuppressWarnings("unchecked")
        Map<String, Object> coverage = (Map<String, Object>) result.getData().get("coverage");
        assertThat(coverage).containsEntry("trace_limit", 1)
                .containsEntry("traces_scanned", 1)
                .containsEntry("truncated", true)
                .containsEntry("warnings", List.of("TRACE_LIMIT_REACHED"));
    }

    @Test
    @DisplayName("Zipkin 失败分档：未配置/超时/坏响应/空返回 ⇒ 200 + partial=true + 固定 errors + 空 traces")
    void zipkinFailureModesArePartialNot500() {
        stubFetch(TraceWindowStore.TraceWindowFetch.failure(
                TraceStore.Status.NOT_CONFIGURED, "ZIPKIN_NOT_CONFIGURED"));
        CommonResult<Map<String, Object>> notConfigured = controller.serviceTraces("mall-gateway", "15m", null);
        assertThat(notConfigured.getCode()).isEqualTo(200);
        assertThat(notConfigured.getData().get("partial")).isEqualTo(true);
        assertThat(notConfigured.getData().get("traces")).isEqualTo(List.of());
        assertThat(firstError(notConfigured)).containsEntry("source", "zipkin")
                .containsEntry("code", "ZIPKIN_NOT_CONFIGURED").containsEntry("retryable", false);

        stubFetch(TraceWindowStore.TraceWindowFetch.failure(
                TraceStore.Status.UNAVAILABLE, "ZIPKIN_TIMEOUT"));
        CommonResult<Map<String, Object>> timeout = controller.serviceTraces("mall-gateway", "15m", null);
        assertThat(timeout.getCode()).isEqualTo(200);
        assertThat(timeout.getData().get("partial")).isEqualTo(true);
        assertThat(timeout.getData().get("traces")).isEqualTo(List.of());
        assertThat(firstError(timeout)).containsEntry("code", "ZIPKIN_TIMEOUT").containsEntry("retryable", true);

        stubFetch(TraceWindowStore.TraceWindowFetch.failure(
                TraceStore.Status.UNAVAILABLE, "ZIPKIN_BAD_BODY"));
        CommonResult<Map<String, Object>> badBody = controller.serviceTraces("mall-gateway", "15m", null);
        assertThat(badBody.getCode()).isEqualTo(200);
        assertThat(badBody.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(badBody)).containsEntry("code", "ZIPKIN_BAD_BODY").containsEntry("retryable", true);

        when(store.tracesByService(eq("mall-gateway"), anyLong(), anyLong(), anyInt())).thenReturn(null);
        CommonResult<Map<String, Object>> nullFetch = controller.serviceTraces("mall-gateway", "15m", null);
        assertThat(nullFetch.getCode()).isEqualTo(200);
        assertThat(nullFetch.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(nullFetch)).containsEntry("code", "ZIPKIN_UNAVAILABLE").containsEntry("retryable", true);

        TraceStore plain = mock(TraceStore.class);
        OpsObservabilityController plainController = new OpsObservabilityController(
                new OpsObservabilityService(new OpsObservabilityRepository(null, new ObjectMapper()),
                        plain, null, "dev", 2000));
        CommonResult<Map<String, Object>> plainResult = plainController.serviceTraces("mall-gateway", "15m", null);
        assertThat(plainResult.getCode()).isEqualTo(200);
        assertThat(plainResult.getData().get("partial")).isEqualTo(true);
        assertThat(firstError(plainResult)).containsEntry("code", "ZIPKIN_NOT_CONFIGURED").containsEntry("retryable", false);
        assertThat(plainResult.getData().get("traces")).isEqualTo(List.of());
    }

    @Test
    @DisplayName("mall.ops.enabled 门控与 /ops/observability/service-traces GET 映射在位")
    void controllerIsGatedAndMappedUnderObservability() throws Exception {
        ConditionalOnProperty gate = OpsObservabilityController.class.getAnnotation(ConditionalOnProperty.class);
        assertThat(gate).isNotNull();
        assertThat(gate.name()).containsExactly("mall.ops.enabled");
        assertThat(gate.havingValue()).isEqualTo("true");

        RequestMapping classMapping = OpsObservabilityController.class.getAnnotation(RequestMapping.class);
        assertThat(classMapping).isNotNull();
        assertThat(classMapping.value()).containsExactly("/ops/observability");

        Method method = OpsObservabilityController.class.getDeclaredMethod(
                "serviceTraces", String.class, String.class, String.class);
        RequestMapping methodMapping = method.getAnnotation(RequestMapping.class);
        assertThat(methodMapping).isNotNull();
        assertThat(methodMapping.value()).containsExactly("/service-traces");
        assertThat(methodMapping.method()).containsExactly(RequestMethod.GET);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstError(CommonResult<Map<String, Object>> result) {
        List<Map<String, Object>> errors = (List<Map<String, Object>>) result.getData().get("errors");
        assertThat(errors).hasSize(1);
        return errors.get(0);
    }
}
