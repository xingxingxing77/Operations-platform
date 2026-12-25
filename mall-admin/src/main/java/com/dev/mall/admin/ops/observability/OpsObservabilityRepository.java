package com.dev.mall.admin.ops.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 可观测读面的数据库访问层（F-P3-1 从 {@code OpsObservabilityController} 原样搬出）。
 *
 * <p>只做两件事：执行只读 SQL、把 JSON 列解析成对象。业务判断、响应信封、错误分档都在
 * {@link OpsObservabilityService}；本类不记日志、不吞异常。
 *
 * <p>条数上限 {@link #MAX_LIMIT} 是两层共用的同一个数：4 处 SQL 的 {@code LIMIT} 由本类夹紧，
 * 日志查询的条数由 Service 调 {@link #clamp(int)} 夹紧。
 */
@Repository
public class OpsObservabilityRepository {

    /** 列表上限 100（与既有分页上界一致）；Service 与 SQL 两层共用。 */
    static final int MAX_LIMIT = 100;

    private static final String TRACE_LINK_COLUMNS = "source_trace_id, source_span_id, target_trace_id,"
            + " target_span_id, relation_type, source_event_id, object_type, object_id, order_id,"
            + " run_id, occurred_at, observed_at, source";

    private final DataSource dataSource;
    /** 只用于解析查询结果里的 JSON 列（{@code parseJson}）；跟着查询执行器走，不留在业务层。 */
    private final ObjectMapper objectMapper;

    public OpsObservabilityRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = objectMapper;
    }

    public static int clamp(int limit) {
        if (limit < 1) {
            return 1;
        }
        return Math.min(limit, MAX_LIMIT);
    }

    public List<Map<String, Object>> candidatesByOrderSn(String orderSn) throws SQLException {
        return query("SELECT id AS order_id, order_sn, create_time FROM oms_order"
                + " WHERE order_sn = ? ORDER BY id ASC LIMIT 20", orderSn);
    }

    public List<Map<String, Object>> candidatesById(String orderId) throws SQLException {
        long id;
        try {
            id = Long.parseLong(orderId);
        } catch (NumberFormatException e) {
            return new ArrayList<>();
        }
        return query("SELECT id AS order_id, order_sn, create_time FROM oms_order"
                + " WHERE id = ? LIMIT 1", id);
    }

    public List<Map<String, Object>> timelineFacts(long orderId, String flowKind, int limit) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT stage_code, stage_version, flow_kind, object_type, object_id, order_id, order_sn,"
                        + " correlation_id, state, occurred_at, observed_at, committed_at, source_clock,"
                        + " source, source_event_id, trace_id, payload_redacted"
                        + " FROM ops_trade_fact WHERE order_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(orderId);
        if (flowKind != null && !flowKind.isBlank()) {
            sql.append(" AND flow_kind = ?");
            args.add(flowKind.trim());
        }
        // 按事实被记录的顺序排（observed_at）；⛔ 按 occurred_at 排会把时钟倒挂抹平，
        // 那样 withDurations 永远看不到 anomaly —— 倒挂必须在输出里可见。
        sql.append(" ORDER BY observed_at ASC, id ASC LIMIT ?");
        args.add(clamp(limit));
        return query(sql.toString(), args.toArray());
    }

    public List<Map<String, Object>> messageAttempts(Long orderId, String messageId, int limit) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT message_id, business_key, event_type, stage, publish_attempt_id,"
                        + " delivery_attempt_id, parent_attempt_id, queue_name, exchange_name,"
                        + " routing_key, redelivered, order_id, correlation_id, trace_id, state,"
                        + " reason, occurred_at, observed_at, source, payload_redacted"
                        + " FROM ops_message_attempt WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (orderId != null) {
            sql.append(" AND order_id = ?");
            args.add(orderId);
        }
        if (messageId != null && !messageId.isBlank()) {
            sql.append(" AND message_id = ?");
            args.add(messageId.trim());
        }
        sql.append(" ORDER BY occurred_at ASC, id ASC LIMIT ?");
        args.add(clamp(limit));
        return query(sql.toString(), args.toArray());
    }

    public List<Map<String, Object>> observationSnapshots(String source, Long orderId, int limit) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT observation_id, source, object_type, object_id, order_id, observed_at,"
                        + " freshness_seconds, completeness, error_code, error_message, metrics,"
                        + " collector_version FROM ops_observation_snapshot WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (source != null && !source.isBlank()) {
            sql.append(" AND source = ?");
            args.add(source.trim());
        }
        if (orderId != null) {
            sql.append(" AND order_id = ?");
            args.add(orderId);
        }
        sql.append(" ORDER BY observed_at DESC, id DESC LIMIT ?");
        args.add(clamp(limit));
        return query(sql.toString(), args.toArray());
    }

    public List<Map<String, Object>> traceLinksByOrder(long orderId, Long runId, int limit) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT ").append(TRACE_LINK_COLUMNS)
                .append(" FROM ops_trace_link WHERE order_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(orderId);
        if (runId != null) {
            sql.append(" AND run_id = ?");
            args.add(runId);
        }
        sql.append(" ORDER BY observed_at DESC, id DESC LIMIT ?");
        args.add(clamp(limit));
        return query(sql.toString(), args.toArray());
    }

    public List<Map<String, Object>> traceLinksByTrace(String traceId) throws SQLException {
        return query("SELECT " + TRACE_LINK_COLUMNS + " FROM ops_trace_link"
                + " WHERE source_trace_id = ? OR target_trace_id = ?"
                + " ORDER BY observed_at DESC, id DESC LIMIT ?", traceId, traceId, 50);
    }

    public List<Map<String, Object>> traceSpans(String kind, String traceId) throws SQLException {
        return query("SELECT span_name, span_index, parent_span_id, start_time, end_time, status,"
                + " source_ref, derived_at FROM ops_trace_span"
                + " WHERE trace_kind = ? AND trace_id = ? ORDER BY span_index ASC, id ASC",
                kind, traceId);
    }

    /** 只读查询：值一律占位符；JSON 列解析成对象，解析失败原样返回字符串（⛔ 静默丢字段）。 */
    private List<Map<String, Object>> query(String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = statement.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                int columns = meta.getColumnCount();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= columns; i++) {
                        String label = meta.getColumnLabel(i);
                        Object value = rs.getObject(i);
                        if (value instanceof String
                                && "JSON".equalsIgnoreCase(meta.getColumnTypeName(i))) {
                            row.put(label, parseJson((String) value));
                        } else {
                            row.put(label, value);
                        }
                    }
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    private Object parseJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(raw, Object.class);
        } catch (Exception e) {
            return raw;
        }
    }
}
