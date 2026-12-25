package com.dev.mall.admin.ops.observability;

import com.dev.mall.admin.ops.observability.OpsObservabilityController;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.observability.LogStore;
import com.dev.mall.admin.ops.observability.OpsObservabilityRepository;
import com.dev.mall.admin.ops.observability.OpsObservabilityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L1e 日志读口：必须至少一个关联标识；存储未配置/不可用分档；只回 store 已脱敏的条目。
 */
@DisplayName("L1e 日志查询读口")
class OpsObservabilityLogControllerTest {

    private OpsObservabilityController controller;
    private OpsObservabilityService service;
    private final AtomicReference<LogStore.LogQuery> seen = new AtomicReference<>();
    private LogStore store;

    @BeforeEach
    void setUp() {
        store = query -> {
            seen.set(query);
            return LogStore.LogFetch.ok(List.of(Map.of("timestamp", "2026-10-25T10:00:00Z",
                    "level", "ERROR", "body_redacted", "token=***")), 1);
        };
        service = new OpsObservabilityService(
                new OpsObservabilityRepository(null, new ObjectMapper()), null, store);
        controller = new OpsObservabilityController(service);
    }

    @Test
    void requiresAtLeastOneIdentifier() {
        CommonResult<Map<String, Object>> result = controller.logs(
                null, null, null, null, null, null, null, null, null, null, 50);
        assertThat(result.getCode()).isEqualTo(400);
        assertThat(result.getMessage()).isEqualTo("LOG_QUERY_REQUIRES_IDENTIFIER");
        assertThat(seen.get()).isNull();
    }

    @Test
    void objectTypeWithoutIdIsRejected() {
        CommonResult<Map<String, Object>> result = controller.logs(
                null, "order", null, null, null, null, null, null, null, null, 50);
        assertThat(result.getCode()).isEqualTo(400);
        assertThat(result.getMessage()).isEqualTo("OBJECT_REF_INCOMPLETE");
    }

    @Test
    void invalidTraceIdAndTimeAreRejectedBeforeStore() {
        assertThat(controller.logs(null, null, null, null, null, "not-a-trace",
                null, null, null, null, 50).getMessage()).isEqualTo("TRACE_ID_INVALID");
        assertThat(controller.logs("42", null, null, null, null, null,
                null, null, "yesterday", null, 50).getMessage()).isEqualTo("LOG_TIME_INVALID");
        assertThat(controller.logs("42", null, null, null, null, null,
                null, null, "2026-10-26T00:00:00Z", "2026-10-25T00:00:00Z", 50).getMessage())
                .isEqualTo("LOG_TIME_RANGE_INVALID");
        assertThat(seen.get()).isNull();
    }

    @Test
    void okQueryReturnsItemsAndPassesFilters() {
        CommonResult<Map<String, Object>> result = controller.logs(
                "42", null, null, "corr-1", null, null, "ERROR", "portal",
                "2026-10-25T00:00:00Z", "2026-10-26T00:00:00Z", 500);

        assertThat(result.getCode()).isEqualTo(200);
        Map<String, Object> data = result.getData();
        assertThat(data.get("availability")).isEqualTo("ok");
        assertThat(data.get("total")).isEqualTo(1L);
        assertThat(data.get("sampling_rate")).isNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) data.get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("level")).isEqualTo("ERROR");
        assertThat(seen.get()).isNotNull();
        assertThat(seen.get().limit()).isEqualTo(100);
        assertThat(seen.get().orderId()).isEqualTo("42");
        assertThat(seen.get().correlationId()).isEqualTo("corr-1");
    }

    @Test
    void objectRefIsJoinedFromTypeAndId() {
        controller.logs(null, "order", "42", null, null, null,
                null, null, null, null, 50);
        assertThat(seen.get().objectRef()).isEqualTo("order:42");
    }

    @Test
    void storeNotConfiguredIsPartialNotAnEmptySuccess() {
        ReflectionTestUtils.setField(service, "logStore",
                (LogStore) query -> LogStore.LogFetch.failure(
                        LogStore.Status.NOT_CONFIGURED, "LOG_STORE_NOT_CONFIGURED"));

        CommonResult<Map<String, Object>> result = controller.logs(
                "42", null, null, null, null, null, null, null, null, null, 50);
        Map<String, Object> data = result.getData();

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(data.get("availability")).isEqualTo("not_configured");
        assertThat(data.get("partial")).isEqualTo(true);
        assertThat(data.get("items")).isEqualTo(List.of());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) data.get("errors");
        assertThat(errors.get(0).get("code")).isEqualTo("LOG_STORE_NOT_CONFIGURED");
    }

    @Test
    void nullStoreIsNotConfigured() {
        ReflectionTestUtils.setField(service, "logStore", null);
        CommonResult<Map<String, Object>> result = controller.logs(
                "42", null, null, null, null, null, null, null, null, null, 50);
        assertThat(result.getData().get("availability")).isEqualTo("not_configured");
        assertThat(result.getData().get("partial")).isEqualTo(true);
    }
}
