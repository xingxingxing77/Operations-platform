package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.incident.OpsIncidentRepository;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import java.sql.CallableStatement;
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
 * 修复计划与审批的数据库访问层（F-P3-6 从 {@code OpsRepairPlanController} 原样搬出）。
 *
 * <p>本类刻意**不持有 DataSource**：所有方法都接收外部 {@code Connection}。连接的开与关由
 * {@link OpsRepairPlanService} 管——两次存储过程调用、审批说明的审计插入、各读口查询
 * 都保持拆分前「各开各的连接」的粒度，本批不合并事务。本类只执行 SQL，不记日志、不吞异常。
 *
 * <p>列表查询的 WHERE 片段由本类的过滤器构造，COUNT 与取页两条语句使用同一份条件，
 * 保证「SQL 字面量逐条比对」能对着同一个文件做。SQL 文本逐字照搬，不改表名、列名和别名。
 */
@Repository
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsRepairPlanRepository {

    /** 列表/详情共用的最新执行关联：一计划最多一条执行（uk_ops_exec_plan），按 max(id) 仍兼容未来多条。 */
    private static final String LATEST_EXECUTION_JOIN = " LEFT JOIN ops_repair_execution le"
            + " ON le.id = (SELECT MAX(e2.id) FROM ops_repair_execution e2 WHERE e2.plan_id = p.id)";

    /** 修复计划列表：总数（旧签名，等价于不带 stage / 登录人身份）。 */
    public Long countRepairPlans(Connection c, Integer status, String incidentNo, String domain,
                          String keyword, Integer riskLevel) throws SQLException {
        return countRepairPlans(c, status, incidentNo, domain, keyword, riskLevel, null, null, false, false);
    }

    /** 修复计划列表：总数。筛选条件由 {@link #repairPlanFilter} 统一构造。 */
    public Long countRepairPlans(Connection c, Integer status, String incidentNo, String domain,
                          String keyword, Integer riskLevel, String stage, String viewer,
                          boolean canApprove, boolean canExecute) throws SQLException {
        Filter f = repairPlanFilter(status, incidentNo, domain, keyword, riskLevel,
                stage, viewer, canApprove, canExecute);
        return jdbcScalar(c, "SELECT COUNT(*) FROM ops_repair_plan p"
                + " JOIN ops_incident i ON i.id = p.incident_id" + f.where(), f.args());
    }

    /** 修复计划列表：取一页（旧签名，等价于不带 stage / 登录人身份）。 */
    public List<Map<String, Object>> listRepairPlans(Connection c, Integer status, String incidentNo,
                                              String domain, String keyword, Integer riskLevel,
                                              int pageSize, int offset) throws SQLException {
        return listRepairPlans(c, status, incidentNo, domain, keyword, riskLevel,
                null, null, false, false, pageSize, offset);
    }

    /**
     * 修复计划列表：取一页。
     *
     * <p>列表要回传发起人，因此必须取 {@code p.created_by}；计划表一直有这一列，漏取会让页面无法显示发起人。
     * 时间列名是 {@code create_time}（ops 相关表统一如此），不要写成 {@code created_at}。
     */
    public List<Map<String, Object>> listRepairPlans(Connection c, Integer status, String incidentNo,
                                              String domain, String keyword, Integer riskLevel,
                                              String stage, String viewer,
                                              boolean canApprove, boolean canExecute,
                                              int pageSize, int offset) throws SQLException {
        Filter f = repairPlanFilter(status, incidentNo, domain, keyword, riskLevel,
                stage, viewer, canApprove, canExecute);
        List<Object> pageArgs = new ArrayList<>(f.args());
        pageArgs.add(pageSize);
        pageArgs.add(offset);
        return jdbcQuery(c, "SELECT p.id, p.incident_id, i.incident_no, p.version, p.action, p.risk_level, p.status,"
                + " p.approval_eligible, p.reason, p.approved_by, p.created_by,"
                + " p.create_time, p.update_time, p.approved_at,"
                + " " + OpsIncidentRepository.domainExpr("i") + " AS domain, i.title AS incident_title,"
                + " i.severity AS incident_severity, i.status AS incident_status, i.order_id, i.order_sn,"
                + " le.id AS latest_execution_id, le.status AS latest_execution_status,"
                + " le.outcome_code AS latest_execution_outcome_code, le.finished_at AS latest_execution_finished_at"
                + " FROM ops_repair_plan p JOIN ops_incident i ON i.id = p.incident_id"
                + LATEST_EXECUTION_JOIN + f.where()
                + " ORDER BY p.id DESC LIMIT ? OFFSET ?", pageArgs);
    }

    /** 队列状态页签的全局计数（Y-P2）：按状态分组，同时回状态 4 中当前登录人自己批准的数量（职责分离用）。 */
    public List<Map<String, Object>> repairPlanStatusCounts(Connection c, String incidentNo, String domain,
                                                     String keyword, Integer riskLevel, String viewer)
            throws SQLException {
        Filter f = repairPlanFilter(null, incidentNo, domain, keyword, riskLevel,
                null, null, false, false);
        List<Object> args = new ArrayList<>();
        args.add(viewer == null ? "" : viewer);
        args.addAll(f.args());
        return jdbcQuery(c, "SELECT p.status, COUNT(*) AS cnt,"
                + " SUM(CASE WHEN p.status = 4 AND p.approved_by = ? THEN 1 ELSE 0 END) AS approved_by_viewer"
                + " FROM ops_repair_plan p JOIN ops_incident i ON i.id = p.incident_id" + f.where()
                + " GROUP BY p.status ORDER BY p.status", args);
    }

    /**
     * 计划关联的诊断运行（Y-P2）：先按事件索引（idx_ops_diag_incident）定位该事件的运行，
     * 再在该事件运行的 repair_plan_created 事件里按事件 id 倒序找最近一条；工作流步骤不混入本字段。
     */
    public Map<String, Object> latestLinkedDiagnosisRun(Connection c, long incidentId, long planId) throws SQLException {
        return jdbcOne(c, "SELECT r.id AS run_id, r.status, r.create_time"
                + " FROM ops_diagnosis_run r JOIN ops_diagnosis_event e ON e.run_id = r.id"
                + " WHERE r.incident_id = ? AND e.event_type = 'repair_plan_created'"
                + " AND JSON_UNQUOTE(JSON_EXTRACT(e.payload, '$.planId')) = ?"
                + " ORDER BY e.id DESC LIMIT 1", incidentId, String.valueOf(planId));
    }

    /** 计划详情上下文：事件摘要、有效业务域、审批时间与最近执行（与 readPlanRow 同一连接内读取）。 */
    public Map<String, Object> readPlanCenterRow(Connection c, long planId) throws SQLException {
        return jdbcOne(c, "SELECT p.approved_at,"
                + " " + OpsIncidentRepository.domainExpr("i") + " AS domain,"
                + " i.title AS incident_title, i.severity AS incident_severity, i.status AS incident_status,"
                + " i.order_id, i.order_sn, le.id AS latest_execution_id, le.status AS latest_execution_status,"
                + " le.outcome_code AS latest_execution_outcome_code, le.finished_at AS latest_execution_finished_at"
                + " FROM ops_repair_plan p LEFT JOIN ops_incident i ON i.id = p.incident_id"
                + LATEST_EXECUTION_JOIN + " WHERE p.id = ?", planId);
    }

    /** 计划及关联事件的当前状态，供详情、预检和审批判断使用。 */
    public Map<String, Object> readPlanRow(Connection c, long planId) throws SQLException {
        return jdbcOne(c, "SELECT p.id, p.incident_id, p.version, p.action, p.risk_level, p.status, p.approval_eligible,"
                + " p.approved_by, p.approved_command_digest, p.reason, p.preconditions, p.params, p.created_by,"
                + " p.create_time, p.update_time, i.incident_no, i.status AS incident_status,"
                + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.order_id')) AS order_id_raw,"
                + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.order_sn')) AS order_sn_raw,"
                + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.amount')) AS amount_raw,"
                + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.currency')) AS currency_raw"
                + " FROM ops_repair_plan p LEFT JOIN ops_incident i ON i.id = p.incident_id WHERE p.id = ?", planId);
    }

    /** 计划详情的状态变更轨迹：按 detail.plan_id 或 event_key 前缀归集审计行。 */
    public List<Map<String, Object>> planStatusHistory(Connection c, long planId) throws SQLException {
        return jdbcQuery(c, "SELECT a.actor, a.action, a.before_state, a.after_state, a.detail, a.event_key, a.create_time"
                        + " FROM ops_audit_event a"
                        + " WHERE JSON_UNQUOTE(JSON_EXTRACT(a.detail, '$.plan_id')) = ? OR a.event_key LIKE ?"
                        + " ORDER BY a.id ASC",
                String.valueOf(planId), "plan:" + planId + ":%");
    }

    /** 执行记录列表：总数。 */
    public Long countExecutions(Connection c, Long planId, Integer status) throws SQLException {
        Filter f = executionFilter(planId, status);
        return jdbcScalar(c, "SELECT COUNT(*) FROM ops_repair_execution e" + f.where(), f.args());
    }

    /** 执行记录列表：取一页。 */
    public List<Map<String, Object>> listExecutions(Connection c, Long planId, Integer status,
                                             int pageSize, int offset) throws SQLException {
        Filter f = executionFilter(planId, status);
        List<Object> pageArgs = new ArrayList<>(f.args());
        pageArgs.add(pageSize);
        pageArgs.add(offset);
        return jdbcQuery(c, "SELECT e.id, e.plan_id, e.plan_version, e.order_id, e.action, e.status, e.outcome_code,"
                + " e.fence, e.finished_at, e.create_time FROM ops_repair_execution e" + f.where()
                + " ORDER BY e.id DESC LIMIT ? OFFSET ?", pageArgs);
    }

    /** 执行记录单行（含预检/校验原始 JSON 列）。 */
    public Map<String, Object> executionRow(Connection c, long executionId) throws SQLException {
        return jdbcOne(c, "SELECT * FROM ops_repair_execution WHERE id = ?", executionId);
    }

    /** 审计轨迹：总数。 */
    public Long countAuditLogs(Connection c, String actor, String action, String dateFrom, String dateTo)
            throws SQLException {
        Filter f = auditFilter(actor, action, dateFrom, dateTo);
        return jdbcScalar(c, "SELECT COUNT(*) FROM ops_audit_event a" + f.where(), f.args());
    }

    /** 审计轨迹：取一页。 */
    public List<Map<String, Object>> listAuditLogs(Connection c, String actor, String action,
                                            String dateFrom, String dateTo, int pageSize, int offset)
            throws SQLException {
        Filter f = auditFilter(actor, action, dateFrom, dateTo);
        List<Object> pageArgs = new ArrayList<>(f.args());
        pageArgs.add(pageSize);
        pageArgs.add(offset);
        return jdbcQuery(c, "SELECT a.id, a.incident_id, a.actor, a.action, a.before_state, a.after_state, a.detail,"
                + " a.request_id, a.create_time FROM ops_audit_event a" + f.where()
                + " ORDER BY a.id DESC LIMIT ? OFFSET ?", pageArgs);
    }

    /** 计划状态迁移过程：调用方决定 from/to 与说明，结果集首行原样返回。 */
    public Map<String, Object> transitionPlan(Connection c, long planId, int from, int to,
                                       String actor, String reason) throws SQLException {
        return callProc(c, "{CALL ops_plan_transition(?,?,?,?,?)}", planId, from, to, actor, reason);
    }

    /** 批准过程：版本比对与审批资格消费由过程内部原子完成，结果集首行原样返回。 */
    public Map<String, Object> approvePlan(Connection c, long planId, int version, String approver,
                                    int schemaVersion) throws SQLException {
        return callProc(c, "{CALL ops_approve_plan(?,?,?,?)}", planId, version, approver, schemaVersion);
    }

    /**
     * 批准成功后追加审批说明：一条 {@code action=NOTE} 的审计记录，审计表只增不改。
     *
     * <p>{@code event_key} 由计划、版本和审批人拼成，同一版本只能批准一次，重放会撞唯一键，因此天然幂等。
     */
    public void insertApprovalComment(Connection c, long incidentId, String approver,
                               String detailJson, String eventKey) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ops_audit_event (incident_id, actor, action, before_state, after_state,"
                        + " detail, event_key) VALUES (?,?,?,?,?,CAST(? AS JSON),?)")) {
            ps.setLong(1, incidentId);
            ps.setString(2, approver);
            ps.setString(3, "NOTE");
            ps.setString(4, "4");
            ps.setString(5, "4");
            ps.setString(6, detailJson);
            ps.setString(7, eventKey);
            ps.executeUpdate();
        }
    }

    // ------------------------------------------------------------------
    // 筛选条件：与拆分前逐字一致，COUNT 与取页共用
    // ------------------------------------------------------------------

    private record Filter(String where, List<Object> args) {
    }

    private static Filter repairPlanFilter(Integer status, String incidentNo, String domain,
                                           String keyword, Integer riskLevel, String stage, String viewer,
                                           boolean canApprove, boolean canExecute) {
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (status != null) {
            where.append(" AND p.status = ?");
            args.add(status);
        }
        if (incidentNo != null && !incidentNo.isEmpty()) {
            where.append(" AND i.incident_no = ?");
            args.add(incidentNo);
        }
        if (domain != null && !domain.isEmpty()) {
            where.append(" AND ").append(OpsIncidentRepository.domainExpr("i")).append(" = ?");
            args.add(domain);
        }
        if (riskLevel != null) {
            where.append(" AND p.risk_level = ?");
            args.add(riskLevel);
        }
        if (stage != null && !stage.isEmpty()) {
            appendStageFilter(where, args, stage, viewer, canApprove, canExecute);
        }
        if (keyword != null && !keyword.isEmpty()) {
            String pattern = "%" + escapeLike(keyword) + "%";
            where.append(" AND (CAST(p.id AS CHAR) LIKE ? OR p.action LIKE ? OR i.incident_no LIKE ?"
                    + " OR i.title LIKE ? OR i.order_sn LIKE ? OR CAST(i.order_id AS CHAR) LIKE ?)");
            for (int i = 0; i < 6; i++) {
                args.add(pattern);
            }
        }
        return new Filter(where.toString(), args);
    }

    /** 服务端状态页签筛选；pending_my_action 按当前登录人的审批/执行权限与职责分离计算。 */
    private static void appendStageFilter(StringBuilder where, List<Object> args, String stage,
                                          String viewer, boolean canApprove, boolean canExecute) {
        switch (stage) {
            case "waiting_precheck" -> where.append(" AND p.status IN (1, 2)");
            case "waiting_approval" -> where.append(" AND p.status = 3");
            case "waiting_execute" -> where.append(" AND p.status = 4");
            case "pending_human" -> where.append(" AND p.status IN (3, 4)");
            case "in_progress" -> where.append(" AND p.status IN (5, 6)");
            case "finished" -> where.append(" AND p.status IN (7, 8, 9, 10, 11)");
            case "pending_my_action" -> {
                List<String> parts = new ArrayList<>();
                if (canApprove) parts.add("p.status = 3");
                if (canExecute) {
                    if (viewer != null && !viewer.isEmpty()) {
                        parts.add("(p.status = 4 AND (p.approved_by IS NULL OR p.approved_by <> ?))");
                        args.add(viewer);
                    } else {
                        parts.add("p.status = 4");
                    }
                }
                if (parts.isEmpty()) {
                    where.append(" AND 1 = 0");
                } else {
                    where.append(" AND (").append(String.join(" OR ", parts)).append(")");
                }
            }
            default -> where.append(" AND 1 = 0");
        }
    }

    /** LIKE 字面匹配：转义通配符反斜杠、%、_，防止用户关键词被当模式。 */
    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static Filter executionFilter(Long planId, Integer status) {
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (planId != null) {
            where.append(" AND e.plan_id = ?");
            args.add(planId);
        }
        if (status != null) {
            where.append(" AND e.status = ?");
            args.add(status);
        }
        return new Filter(where.toString(), args);
    }

    private static Filter auditFilter(String actor, String action, String dateFrom, String dateTo) {
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (actor != null && !actor.isEmpty()) {
            where.append(" AND a.actor = ?");
            args.add(actor);
        }
        if (action != null && !action.isEmpty()) {
            where.append(" AND a.action = ?");
            args.add(action);
        }
        if (dateFrom != null && !dateFrom.isEmpty()) {
            where.append(" AND a.create_time >= ?");
            args.add(dateFrom);
        }
        if (dateTo != null && !dateTo.isEmpty()) {
            where.append(" AND a.create_time <= ?");
            args.add(dateTo);
        }
        return new Filter(where.toString(), args);
    }

    // ------------------------------------------------------------------
    // 裸 JDBC：ops_* 表没有 MyBatis 生成器映射，SQL 用占位符加静态片段拼接
    // ------------------------------------------------------------------

    /** 执行查询，把每行转成“列名小写 → 值”的有序映射。 */
    private static List<Map<String, Object>> jdbcQuery(Connection c, String sql, List<Object> args)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                return readRows(rs);
            }
        }
    }

    private static List<Map<String, Object>> jdbcQuery(Connection c, String sql, Object... args)
            throws SQLException {
        List<Object> list = new ArrayList<>();
        for (Object a : args) {
            list.add(a);
        }
        return jdbcQuery(c, sql, list);
    }

    /** 查询单行；没有结果返回 null。 */
    private static Map<String, Object> jdbcOne(Connection c, String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(c, sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 查询单个计数；没有结果按 0 处理。 */
    private static Long jdbcScalar(Connection c, String sql, List<Object> args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(c, sql, args);
        if (rows.isEmpty()) {
            return 0L;
        }
        Object value = rows.get(0).values().iterator().next();
        return value == null ? 0L : ((Number) value).longValue();
    }

    /** 调用存储过程，取首个结果集的第一行，列名统一转小写作为键。 */
    private static Map<String, Object> callProc(Connection c, String call, Object... args)
            throws SQLException {
        try (CallableStatement cs = c.prepareCall(call)) {
            for (int i = 0; i < args.length; i++) {
                cs.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = cs.executeQuery()) {
                List<Map<String, Object>> rows = readRows(rs);
                return rows.isEmpty() ? null : rows.get(0);
            }
        }
    }

    /** 把结果集读成行列表，列名统一转小写，避免不同数据库驱动的大小写差异。 */
    private static List<Map<String, Object>> readRows(ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        List<Map<String, Object>> rows = new ArrayList<>();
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
