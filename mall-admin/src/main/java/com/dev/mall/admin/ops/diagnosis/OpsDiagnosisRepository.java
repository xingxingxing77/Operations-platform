package com.dev.mall.admin.ops.diagnosis;

import com.dev.mall.admin.ops.incident.OpsIncidentRepository;

import org.springframework.stereotype.Repository;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 诊断写读的数据库访问层（F-P3-3 从 {@code OpsDiagnosisController} 原样搬出）。
 *
 * <p>本类刻意**不持有 DataSource**：所有方法都接收外部 {@code Connection}。建 run 的
 * 「插入运行 + 写审计 + 推进事件状态」必须落在同一个连接、同一个事务里，连接的开与关、
 * 提交与回滚由 {@link OpsDiagnosisService} 管；本类只执行 SQL，不记日志、不吞异常。
 */
@Repository
public class OpsDiagnosisRepository {

    /** 视为“仍在进行”的状态集合（1 排队、2 运行中、6 取消中），与 active_incident 生成列一致。 */
    private static final String ACTIVE_SET = "(1, 2, 6)";

    /** 按 incident_no 取事件 id；不存在返回 null。 */
    public Map<String, Object> incidentIdByNo(Connection c, String incidentNo) throws SQLException {
        return jdbcOne(c, "SELECT id FROM ops_incident WHERE incident_no = ?", incidentNo);
    }

    /** 查询该故障事件当前的活动运行（排队、运行中、取消中之一）。 */
    public Map<String, Object> activeRun(Connection c, long incidentId) throws SQLException {
        return jdbcOne(c, "SELECT id, status FROM ops_diagnosis_run WHERE incident_id = ?"
                + " AND status IN " + ACTIVE_SET + " LIMIT 1", incidentId);
    }

    /** 插入一条运行记录并返回自增主键；取不到主键视为失败。 */
    public long insertRun(Connection c, long incidentId, String traceparent) throws SQLException {
        // 补课线 L0a：受理时固定排队截止（120s）与收敛 SLO 截止（+5s）；领取后由过程改写为执行截止 + 5s
        // L1c：同时记下触发请求的 traceparent，后台 worker 用它写「触发 trace → 运行根 trace」关系行
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ops_diagnosis_run (incident_id, trace_id, queue_deadline_at, convergence_deadline_at)"
                        + " VALUES (?, ?, DATE_ADD(NOW(), INTERVAL 120 SECOND),"
                        + " DATE_ADD(DATE_ADD(NOW(), INTERVAL 120 SECOND), INTERVAL 5 SECOND))",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, incidentId);
            if (traceparent == null) {
                ps.setNull(2, Types.VARCHAR);
            } else {
                ps.setString(2, traceparent);
            }
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("建 run 未取得自增 id");
                }
                return keys.getLong(1);
            }
        }
    }

    /** 写入创建运行的审计行。操作人、detail JSON 与 event_key 由业务层组装。 */
    public void insertCreateAudit(Connection c, long incidentId, String actor, String detailJson, String eventKey)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ops_audit_event (incident_id, actor, action, before_state, after_state, detail, event_key)"
                        + " VALUES (?, ?, 'CREATE', NULL, 'QUEUED', ?, ?)")) {
            ps.setLong(1, incidentId);
            ps.setString(2, actor);
            ps.setString(3, detailJson);
            ps.setString(4, eventKey);
            ps.executeUpdate();
        }
    }

    /** 把故障事件状态从 OPEN(1) 推进到 IN_PROGRESS(2)；只从 OPEN 推进，其它状态命中 0 行。 */
    public void advanceIncidentToInProgress(Connection c, long incidentId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE ops_incident SET status = 2 WHERE id = ? AND status = 1")) {
            ps.setLong(1, incidentId);
            ps.executeUpdate();
        }
    }

    /** 运行详情所需的全部列；不存在返回 null。 */
    public Map<String, Object> runById(Connection c, long runId) throws SQLException {
        return jdbcOne(c, "SELECT id, incident_id, status, hypotheses, missing_evidence,"
                + " diagnosis, step_trace, model_version, create_time, finished_at,"
                + " queue_deadline_at, started_at, deadline_at, convergence_deadline_at,"
                + " terminal_reason, snapshot_version, plan_generation_status, plan_generation_reason,"
                + " last_event_seq, heartbeat_at,"
                + " CASE WHEN status = 1 AND queue_deadline_at < NOW() THEN 'QUEUE_TIMEOUT'"
                + "      WHEN status IN (2, 6) AND deadline_at < NOW() THEN 'EXECUTION_DEADLINE_EXCEEDED'"
                + "      WHEN status IN (2, 6) AND lease_until < NOW() THEN 'LEASE_EXPIRED'"
                + "      ELSE NULL END AS health_reason"
                + " FROM ops_diagnosis_run WHERE id = ?", runId);
    }

    public boolean runExists(Connection c, long runId) throws SQLException {
        return jdbcOne(c, "SELECT id FROM ops_diagnosis_run WHERE id = ?", runId) != null;
    }

    /** 全局运行列表符合条件的总数；筛选口径与 {@link #listRuns} 相同。 */
    public long countRuns(Connection c, Integer status, String incidentNo) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM ops_diagnosis_run r"
                + " LEFT JOIN ops_incident i ON i.id = r.incident_id WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        appendRunFilters(sql, args, status, incidentNo);
        List<Map<String, Object>> rows = jdbcQuery(c, sql.toString(), args.toArray());
        if (rows.isEmpty()) {
            return 0L;
        }
        Object value = rows.get(0).values().iterator().next();
        return value == null ? 0L : ((Number) value).longValue();
    }

    /**
     * 跨事件运行列表：按 create_time DESC, id DESC 排序分页。
     * 步数与时长复用按事件列表的同一段 SQL 口径；status 传存储值（1~7），incidentNo 精确匹配。
     */
    public List<Map<String, Object>> listRuns(Connection c, Integer status, String incidentNo, int offset, int limit)
            throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT r.id AS run_id, r.id AS id, r.incident_id, i.incident_no,"
                + " r.status, r.create_time, r.finished_at, r.model_version, "
                + OpsIncidentRepository.RUN_STEP_COUNT_SQL + " AS step_count, "
                + OpsIncidentRepository.RUN_DURATION_MS_SQL + " AS duration_ms"
                + " FROM ops_diagnosis_run r LEFT JOIN ops_incident i ON i.id = r.incident_id WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        appendRunFilters(sql, args, status, incidentNo);
        sql.append(" ORDER BY r.create_time DESC, r.id DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbcQuery(c, sql.toString(), args.toArray());
    }

    /** 追加运行列表筛选条件；只拼静态 SQL 片段，参数全部走占位符。 */
    private static void appendRunFilters(StringBuilder sql, List<Object> args, Integer status, String incidentNo) {
        if (status != null) {
            sql.append(" AND r.status = ?");
            args.add(status);
        }
        if (incidentNo != null && !incidentNo.isEmpty()) {
            sql.append(" AND i.incident_no = ?");
            args.add(incidentNo);
        }
    }

    /** 按 seq 升序取出一次运行的全部事件；各读取时视图都只从这一份事件流组装。 */
    public List<Map<String, Object>> events(Connection c, long runId) throws SQLException {
        return jdbcQuery(c, "SELECT seq, event_type, agent_id, task_id, payload, create_time"
                + " FROM ops_diagnosis_event WHERE run_id = ? ORDER BY seq", runId);
    }

    /**
     * 运行事件时间线读口的数据查询：只取普通诊断事件（event_class=1），按 seq 升序游标增量读取。
     * 账务事件（event_class=2）不下发，与 SSE 读事件 SQL 口径一致。
     */
    public List<Map<String, Object>> eventsSince(Connection c, long runId, long sinceSeq, int limit)
            throws SQLException {
        return jdbcQuery(c, "SELECT seq, event_type, agent_id, task_id, payload, create_time"
                + " FROM ops_diagnosis_event WHERE run_id = ? AND event_class = 1 AND seq > ?"
                + " ORDER BY seq ASC LIMIT ?", runId, sinceSeq, limit);
    }

    /**
     * 导出用的全量普通诊断事件：只取 event_class=1、不分页、按 seq 升序。
     * 字段口径与 {@link #eventsSince} 相同（事件时间线读口）。
     */
    public List<Map<String, Object>> eventsAll(Connection c, long runId) throws SQLException {
        return jdbcQuery(c, "SELECT seq, event_type, agent_id, task_id, payload, create_time"
                + " FROM ops_diagnosis_event WHERE run_id = ? AND event_class = 1"
                + " ORDER BY seq ASC", runId);
    }

    /**
     * 调用受限存储过程 {@code ops_request_cancel} 并消费结果集。
     *
     * <p>驱动可能先返回更新计数、再返回过程末尾那条 SELECT，所以保留原来的
     * {@code while (rs == null && cs.getMoreResults())} 循环。结果集为空或没有结果集时
     * 用 {@link CancelOutcome#protocolError} 表达（稳定码 {@code NO_RESULT_SET} / {@code EMPTY_RESULT_SET}）；
     * 中文文案“未返回结果”“结果为空”由业务层还原，数据层不持有用户可见文案。
     */
    public CancelOutcome requestCancel(Connection c, long runId, String actor) throws SQLException {
        try (CallableStatement cs = c.prepareCall("{CALL ops_request_cancel(?, ?)}")) {
            cs.setLong(1, runId);
            cs.setString(2, actor);
            cs.execute();
            ResultSet rs = cs.getResultSet();
            while (rs == null && cs.getMoreResults()) {
                rs = cs.getResultSet(); // 驱动可能先返回更新计数，继续向后取到过程末尾那条 SELECT 结果
            }
            if (rs == null) {
                return CancelOutcome.failure("NO_RESULT_SET");
            }
            try (ResultSet result = rs) {
                if (!result.next()) {
                    return CancelOutcome.failure("EMPTY_RESULT_SET");
                }
                return new CancelOutcome(null,
                        result.getString("result_code"),
                        result.getString("reason"),
                        result.getString("status_name"));
            }
        }
    }

    /**
     * 取消过程的输出：正常时三个字段都有值；协议异常（没有结果集/结果集为空）时
     * {@code protocolError} 非空，业务层按 {@code WRITE_FAILED：<原文>} 返回。
     */
    public record CancelOutcome(String protocolError, String resultCode, String reason, String statusName) {

        public static CancelOutcome failure(String protocolError) {
            return new CancelOutcome(protocolError, null, null, null);
        }
    }

    /** 执行查询，把每行转成“列名小写 → 值”的映射。 */
    private static List<Map<String, Object>> jdbcQuery(Connection c, String sql, Object... args)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                List<Map<String, Object>> rows = new ArrayList<>();
                java.sql.ResultSetMetaData meta = rs.getMetaData();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        row.put(meta.getColumnLabel(i).toLowerCase(), rs.getObject(i));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    /** 执行查询并返回第一行，没有结果时返回 null。 */
    private static Map<String, Object> jdbcOne(Connection c, String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(c, sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
