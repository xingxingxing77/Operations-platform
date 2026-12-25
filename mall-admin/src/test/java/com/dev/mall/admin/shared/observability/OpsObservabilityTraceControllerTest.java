package com.dev.mall.admin.shared.observability;

import com.dev.mall.admin.ops.observability.OpsObservabilityController;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.observability.TraceStore;
import com.dev.mall.admin.ops.observability.OpsObservabilityRepository;
import com.dev.mall.admin.ops.observability.OpsObservabilityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.OngoingStubbing;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * L1c 读口：订单 trace 摘要、单条 trace 的 span/completeness、以及 DB/存储失败分档。
 *
 * <p>不启容器、不连真 Zipkin：JDBC 用 Mockito，存储用接口替身。⛔ 把"存储不可用"
 * 折成空 span 列表；`partial/errors/completeness/availability` 必须能区分四种脸。
 */
@DisplayName("L1c trace 读口（订单关联 + 单条详情）")
class OpsObservabilityTraceControllerTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SOURCE_TRACE_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String[] LINK_LABELS = {
            "source_trace_id", "source_span_id", "target_trace_id", "target_span_id",
            "relation_type", "source_event_id", "object_type", "object_id", "order_id",
            "run_id", "occurred_at", "observed_at", "source"
    };

    private DataSource dataSource;
    private TraceStore traceStore;
    private OpsObservabilityController controller;

    @BeforeEach
    void setUp() {
        dataSource = mock(DataSource.class);
        traceStore = mock(TraceStore.class);
        controller = new OpsObservabilityController(new OpsObservabilityService(
                new OpsObservabilityRepository(dataSource, new ObjectMapper()), traceStore, null));
    }

    private void mockRows(String[] labels, Object[]... rows) throws SQLException {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(labels.length);
        for (int i = 0; i < labels.length; i++) {
            when(meta.getColumnLabel(i + 1)).thenReturn(labels[i]);
            when(meta.getColumnTypeName(i + 1)).thenReturn("VARCHAR");
            Object[] values = new Object[rows.length];
            for (int r = 0; r < rows.length; r++) {
                values[r] = rows[r][i];
            }
            if (values.length == 0) {
                continue;
            }
            if (values.length == 1) {
                when(rs.getObject(i + 1)).thenReturn(values[0]);
            } else {
                when(rs.getObject(i + 1)).thenReturn(values[0], Arrays.copyOfRange(values, 1, values.length));
            }
        }
        OngoingStubbing<Boolean> next = when(rs.next());
        for (int i = 0; i < rows.length; i++) {
            next = next.thenReturn(true);
        }
        next.thenReturn(false);
    }

    private static Object[] linkRow() {
        return new Object[]{
                SOURCE_TRACE_ID, "1111111111111111", TRACE_ID, "2222222222222222",
                "mq_publish_consume", "evt-1", "order", "12", 12L,
                null, "2026-10-25 10:00:00", "2026-10-25 10:00:01", "portal"
        };
    }

    private static TraceStore.SpanView span() {
        return new TraceStore.SpanView(
                "00f067aa0ba902b7", null, "gateway", "GET /api/orders",
                "2026-10-25T00:00:00Z", 1000L, "SERVER", Map.of("safe", "ok"));
    }

    @Test
    void invalidOrderIdIsRejectedBeforeDbOrStore() {
        CommonResult<Map<String, Object>> result = controller.orderTraces("abc", null, 20);

        assertThat(result.getCode()).isEqualTo(400);
        assertThat(result.getMessage()).isEqualTo("ORDER_ID_INVALID");
        verify(traceStore, never()).fetch(anyString());
    }

    @Test
    void orderTracesReadsLinksAndSummarizesBothSides() throws Exception {
        mockRows(LINK_LABELS, linkRow());
        when(traceStore.fetch(anyString()))
                .thenReturn(TraceStore.TraceFetch.ok(List.of(span()), false));

        CommonResult<Map<String, Object>> result = controller.orderTraces("12", null, 20);
        Map<String, Object> data = result.getData();

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(data.get("link_count")).isEqualTo(1);
        assertThat(data.get("partial")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> traces = (List<Map<String, Object>>) data.get("traces");
        assertThat(traces).hasSize(2);
        Map<String, Object> target = traces.stream()
                .filter(row -> TRACE_ID.equals(row.get("trace_id")))
                .findFirst().orElseThrow();
        assertThat(target.get("availability")).isEqualTo("ok");
        assertThat(target.get("span_count")).isEqualTo(1);
        assertThat(target.get("duration_us")).isEqualTo(1000L);
        assertThat(String.valueOf(target.get("services"))).contains("gateway");
        assertThat(String.valueOf(target.get("roles"))).contains("target");
    }

    @Test
    void orderTracesDbFailureIsPartialNotAnEmptySuccess() throws Exception {
        when(dataSource.getConnection()).thenThrow(new SQLException("boom"));

        CommonResult<Map<String, Object>> result = controller.orderTraces("12", null, 20);
        Map<String, Object> data = result.getData();

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(data.get("partial")).isEqualTo(true);
        assertThat(data.get("links")).isEqualTo(List.of());
        assertThat(data.get("traces")).isEqualTo(List.of());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) data.get("errors");
        assertThat(errors.get(0).get("code")).isEqualTo("TRACE_LINK_READ_FAILED");
        verify(traceStore, never()).fetch(anyString());
    }

    @Test
    void traceDetailCompleteWhenStoreReturnsSpans() throws Exception {
        mockRows(LINK_LABELS);
        when(traceStore.fetch(TRACE_ID))
                .thenReturn(TraceStore.TraceFetch.ok(List.of(span()), false));

        CommonResult<Map<String, Object>> result = controller.traceDetail(TRACE_ID);
        Map<String, Object> data = result.getData();

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(data.get("completeness")).isEqualTo("complete");
        assertThat(data.get("span_count")).isEqualTo(1);
        assertThat(data.get("partial")).isEqualTo(false);
        assertThat(data.get("links")).isEqualTo(List.of());
    }

    @Test
    void traceDetailNotConfiguredIsNotAnEmptyCompleteTrace() throws Exception {
        mockRows(LINK_LABELS);
        when(traceStore.fetch(TRACE_ID))
                .thenReturn(TraceStore.TraceFetch.failure(TraceStore.Status.NOT_CONFIGURED, "ZIPKIN_NOT_CONFIGURED"));

        CommonResult<Map<String, Object>> result = controller.traceDetail(TRACE_ID);
        Map<String, Object> data = result.getData();

        assertThat(data.get("completeness")).isEqualTo("not_configured");
        assertThat(data.get("partial")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) data.get("errors");
        assertThat(errors.get(0).get("code")).isEqualTo("ZIPKIN_NOT_CONFIGURED");
    }

    @Test
    void traceDetailKeepsSpansWhenLinkQueryFails() throws Exception {
        when(dataSource.getConnection()).thenThrow(new SQLException("boom"));
        when(traceStore.fetch(TRACE_ID))
                .thenReturn(TraceStore.TraceFetch.ok(List.of(span()), false));

        CommonResult<Map<String, Object>> result = controller.traceDetail(TRACE_ID);
        Map<String, Object> data = result.getData();

        assertThat(data.get("completeness")).isEqualTo("complete");
        assertThat(data.get("span_count")).isEqualTo(1);
        assertThat(data.get("partial")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) data.get("errors");
        assertThat(errors.get(0).get("code")).isEqualTo("TRACE_LINK_READ_FAILED");
    }

    @Test
    void invalidTraceIdIsRejectedBeforeStore() {
        CommonResult<Map<String, Object>> result = controller.traceDetail("not-a-trace");

        assertThat(result.getCode()).isEqualTo(400);
        assertThat(result.getMessage()).isEqualTo("TRACE_ID_INVALID");
        verify(traceStore, never()).fetch(anyString());
    }
}
