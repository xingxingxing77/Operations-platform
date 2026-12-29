package com.dev.mall.admin.ops.incident;

import org.springframework.stereotype.Repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 异常事件接口的数据库访问层（F-P3-4 从 {@code OpsIncidentController} 原样搬出）。
 *
 * <p>本类刻意**不持有 DataSource**：所有方法都接收外部 {@code Connection}。报障与关单的
 * 「多条写入同一提交点」由 {@link OpsIncidentService} 管；本类只执行 SQL，不记日志、不吞异常，
 * 唯一键冲突原样抛出（业务层要靠异常消息里的键名判断归并/重试）。
 *
 * <p>活动状态集合 {@link #ACTIVE_SET} = (1, 2, 3, 5) 是**事件**的状态集，与诊断运行状态集合
 * (1, 2, 6) 含义不同，⛔ 不合并；状态名同理（6 在这里是 CLOSED，在诊断里是 CANCELLING）。
 */
@Repository
public class OpsIncidentRepository {

    /** 活动状态集合：1 OPEN、2 IN_PROGRESS、3 WAITING_REPAIR、5 ESCALATED，与表上生成列 fingerprint_active 一致。 */
    private static final String ACTIVE_SET = "(1, 2, 3, 5)";
    /**
     * 业务域（A~E）的指纹派生部分：指纹文法为 {@code {规则id}:{对象主键}:{对象表名}}，
     * 规则 id 的首字母（A1、B3 等）就是业务域；人工报障的规则位固定为 MANUAL，归入订单域 A。
     * 人工报障可在 {@code domain_override} 显式指定 A~E（NULL=按指纹派生），读取与筛选统一走
     * {@code COALESCE(domain_override, 指纹派生)}（{@code domainExpr}），⛔ 在 Java 侧再拼第二份 domain 来源。
     */
    private static final String DERIVED_DOMAIN_EXPR = "CASE WHEN fingerprint LIKE 'MANUAL:%' THEN 'A'"
            + " WHEN LEFT(fingerprint, 1) IN ('A', 'B', 'C', 'D', 'E') THEN LEFT(fingerprint, 1)"
            + " ELSE 'UNKNOWN' END";

    public static String domainExpr(String alias) {
        return "COALESCE(" + alias + ".domain_override, "
                + DERIVED_DOMAIN_EXPR.replace("fingerprint", alias + ".fingerprint") + ")";
    }

    /** 定向调查运行在 diagnosis JSON 里带 kind=directed_investigation 标记；正常诊断/统计查询需排除它们。 */
    static final String RUN_NOT_DIRECTED_SQL =
            "COALESCE(JSON_UNQUOTE(JSON_EXTRACT(r.diagnosis, '$.kind')), '') <> 'directed_investigation'";

    /** 最新修复计划状态（列表/详情/写口回读共用）。 */
    private static final String PLAN_STATUS_SUBQUERY = " (SELECT p.status FROM ops_repair_plan p"
            + " WHERE p.incident_id = i.id AND p.plan_active IS NOT NULL ORDER BY p.id DESC LIMIT 1) AS plan_status";

    /** 最新一次正常诊断运行状态（排除定向调查运行）。 */
    private static final String LATEST_RUN_STATUS_SUBQUERY = " (SELECT r.status FROM ops_diagnosis_run r"
            + " WHERE r.incident_id = i.id AND " + RUN_NOT_DIRECTED_SQL
            + " ORDER BY r.id DESC LIMIT 1) AS latest_run_status";

    /** 最新活动普通诊断运行 id（status 1/2/6，排除定向调查）；无活动运行返回 NULL。 */
    private static final String ACTIVE_RUN_ID_SUBQUERY = " (SELECT r.id FROM ops_diagnosis_run r"
            + " WHERE r.incident_id = i.id AND " + RUN_NOT_DIRECTED_SQL + " AND r.status IN (1, 2, 6)"
            + " ORDER BY r.id DESC LIMIT 1) AS active_run_id";

    /** 写入接口回读用的列，与列表接口的行字段一致；负责人展示名走 ums_admin 左连接；不把表的全部列直接返回给前端。 */
    private static final String INCIDENT_SELECT = "SELECT i.incident_no, i.type, i.severity, i.status, i.title, i.order_sn,"
            + " i.detected_at, i.last_seen_at, i.detect_count, "
            + domainExpr("i") + " AS domain, i.resolved_at, i.owner_admin_id,"
            + " u.username AS owner_username, u.nick_name AS owner_nick_name,"
            + PLAN_STATUS_SUBQUERY + "," + LATEST_RUN_STATUS_SUBQUERY + "," + ACTIVE_RUN_ID_SUBQUERY;

    /** 五个事件读口共用的表源：负责人展示名 LEFT JOIN ums_admin，不改变事件行数。 */
    private static final String INCIDENT_FROM = " FROM ops_incident i LEFT JOIN ums_admin u ON u.id = i.owner_admin_id";

    /** 详情主卡：显式列清单（⛔ SELECT *；domain_override 只进有效域表达式，不作为对外字段暴露）。 */
    private static final String INCIDENT_DETAIL_SELECT = "SELECT i.id, i.create_time, i.update_time, i.incident_no,"
            + " i.fingerprint, i.type, i.severity, i.status, i.order_id, i.order_sn, i.trace_id, i.title,"
            + " i.detected_at, i.last_seen_at, i.detect_count, i.fingerprint_active, i.resolved_at, i.source,"
            + " i.owner_admin_id, u.username AS owner_username, u.nick_name AS owner_nick_name, "
            + domainExpr("i") + " AS domain," + PLAN_STATUS_SUBQUERY + "," + LATEST_RUN_STATUS_SUBQUERY
            + "," + ACTIVE_RUN_ID_SUBQUERY;

    /** 备注接口回读用的列，与审计接口返回的七个字段一致。 */
    private static final String NOTE_SELECT = "SELECT id, actor, action, before_state, after_state, detail,"
            + " create_time";

    /** 关单的合法来源状态：4 RESOLVED、7 FALSE_POSITIVE，目标状态固定为 6 CLOSED。 */
    private static final String CLOSE_SOURCE_STATUSES = "4, 7";
    private static final int CLOSED_STATUS = 6;
    /** 标记误报的目标状态：7 FALSE_POSITIVE（终态，不可撤销；09 §3.1）。 */
    private static final int FALSE_POSITIVE_STATUS = 7;

    public Long countIncidents(Connection c, String where, List<Object> args) throws SQLException {
        List<Map<String, Object>> rows = query(c, "SELECT COUNT(*) FROM ops_incident i" + where, args);
        if (rows.isEmpty()) {
            return 0L;
        }
        Object value = rows.get(0).values().iterator().next();
        return value == null ? 0L : ((Number) value).longValue();
    }

    public List<Map<String, Object>> listIncidents(Connection c, String where, List<Object> args,
                                            int pageSize, int offset) throws SQLException {
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(pageSize);
        pageArgs.add(offset);
        return query(c, "SELECT i.incident_no, i.type, i.severity, i.status, i.title, i.order_sn,"
                + " i.detected_at, i.last_seen_at, i.detect_count, "
                + domainExpr("i") + " AS domain, i.resolved_at,"
                + " i.owner_admin_id, u.username AS owner_username, u.nick_name AS owner_nick_name,"
                + PLAN_STATUS_SUBQUERY + "," + LATEST_RUN_STATUS_SUBQUERY + "," + ACTIVE_RUN_ID_SUBQUERY
                + INCIDENT_FROM + where + " ORDER BY i.id DESC LIMIT ? OFFSET ?", pageArgs);
    }

    /**
     * 当前筛选条件下的各严重度数量：四个键固定为 "1".."4"，缺档补 0。
     * 调用方传入的 where 不含 severity 条件，用于严重度页签的全量计数。
     */
    public Map<String, Long> severityCounts(Connection c, String whereWithoutSeverity, List<Object> args)
            throws SQLException {
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("1", 0L);
        counts.put("2", 0L);
        counts.put("3", 0L);
        counts.put("4", 0L);
        List<Map<String, Object>> rows = query(c, "SELECT i.severity AS severity, COUNT(*) AS cnt"
                + " FROM ops_incident i" + whereWithoutSeverity + " GROUP BY i.severity", args);
        for (Map<String, Object> row : rows) {
            Object severity = row.get("severity");
            if (severity == null) {
                continue;
            }
            String key = String.valueOf(((Number) severity).intValue());
            if (counts.containsKey(key)) {
                counts.put(key, ((Number) row.get("cnt")).longValue());
            }
        }
        return counts;
    }

    /** 列表/筛选用的有效域表达式（表别名 i，COALESCE 覆盖域与指纹派生）；表达式只在本类维护一份。 */
    public String domainExpressionForAlias() {
        return domainExpr("i");
    }

    public Map<String, Object> incidentIdByNo(Connection c, String incidentNo) throws SQLException {
        return queryOne(c, "SELECT id FROM ops_incident WHERE incident_no = ?", incidentNo);
    }

    /** 关单前读取事件 id 与当前状态（只用于 404/409 分流和审计 before_state）。 */
    public Map<String, Object> incidentIdAndStatus(Connection c, String incidentNo) throws SQLException {
        return queryOne(c, "SELECT id, status FROM ops_incident WHERE incident_no = ?", incidentNo);
    }

    /** 回读刚写入的那条事件，字段与列表接口返回的结构一致；行内不含 id。 */
    public Map<String, Object> incidentRow(Connection c, String incidentNo) throws SQLException {
        return queryOne(c, INCIDENT_SELECT + INCIDENT_FROM + " WHERE i.incident_no = ?", incidentNo);
    }

    /** 事件详情的主卡：显式全列 + 派生域 + 负责人展示名。 */
    public Map<String, Object> incidentWithDomain(Connection c, String incidentNo) throws SQLException {
        return queryOne(c, INCIDENT_DETAIL_SELECT + INCIDENT_FROM + " WHERE i.incident_no = ?", incidentNo);
    }

    /** 指派事务先锁事件行并读取当前负责人；行不存在返回 null（调用方转 404 并回滚）。 */
    public Map<String, Object> lockIncidentOwner(Connection c, String incidentNo) throws SQLException {
        return queryOne(c, "SELECT id, owner_admin_id FROM ops_incident WHERE incident_no = ? FOR UPDATE", incidentNo);
    }

    /** 校验负责人账号存在：只取 id（与 G-136 的列级 SELECT 授权一致）。 */
    public Map<String, Object> adminById(Connection c, long adminId) throws SQLException {
        return queryOne(c, "SELECT id FROM ums_admin WHERE id = ?", adminId);
    }

    /** 指派更新只写 owner_admin_id 一列（G-135 的列级 UPDATE 授权）；null = 取消指派。 */
    public int updateIncidentOwner(Connection c, String incidentNo, Long ownerAdminId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE ops_incident SET owner_admin_id = ? WHERE incident_no = ?")) {
            if (ownerAdminId == null) {
                ps.setNull(1, Types.BIGINT);
            } else {
                ps.setLong(1, ownerAdminId);
            }
            ps.setString(2, incidentNo);
            return ps.executeUpdate();
        }
    }

    public Map<String, Object> orderIdBySn(Connection c, String orderSn) throws SQLException {
        return queryOne(c, "SELECT id FROM oms_order WHERE order_sn = ? ORDER BY id LIMIT 1", orderSn);
    }

    /** 同指纹仍在活动状态集合里的既有事件；用于报障归并。 */
    public Map<String, Object> activeIncidentByFingerprint(Connection c, String fingerprint) throws SQLException {
        return queryOne(c, INCIDENT_SELECT + INCIDENT_FROM
                + " WHERE i.fingerprint = ? AND i.status IN " + ACTIVE_SET + " LIMIT 1", fingerprint);
    }

    /** 插入列清单与数据库账号的列级 INSERT 授权一致（G-41 + G-137）：severity 缺省显式写 2，domain_override 可空。 */
    public long insertIncident(Connection c, String incidentNo, String fingerprint, String type, long orderId,
                        String orderSn, String title, Integer severity, String domainOverride) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ops_incident (incident_no, fingerprint,"
                + " type, severity, order_id, order_sn, title, detected_at, source, domain_override)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, NOW(), 2, ?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, incidentNo);
            ps.setString(2, fingerprint);
            ps.setString(3, type);
            ps.setInt(4, severity == null ? 2 : severity);
            ps.setLong(5, orderId);
            ps.setString(6, orderSn);
            ps.setString(7, title);
            if (domainOverride == null) {
                ps.setNull(8, Types.CHAR);
            } else {
                ps.setString(8, domainOverride);
            }
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("报障未取得自增 id");
                }
                return keys.getLong(1);
            }
        }
    }

    /** 把报障正文写成一条人工采集的证据（source_type=1、collected_by=human）。 */
    public void insertEvidence(Connection c, long incidentId, String referenceId, String payloadJson) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ops_incident_evidence (incident_id,"
                + " source_type, reference_id, payload, observed_at, collected_by)"
                + " VALUES (?, 1, ?, ?, NOW(), 'human')")) {
            ps.setLong(1, incidentId);
            ps.setString(2, referenceId);
            ps.setString(3, payloadJson);
            ps.executeUpdate();
        }
    }

    /** 写报障审计（action=CREATE，after_state=OPEN）；detail 由业务层序列化好传入。 */
    public void insertCreateAudit(Connection c, long incidentId, String actor, String detailJson, String eventKey)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ops_audit_event (incident_id, actor,"
                + " action, before_state, after_state, detail, event_key)"
                + " VALUES (?, ?, 'CREATE', NULL, 'OPEN', ?, ?)")) {
            ps.setLong(1, incidentId);
            ps.setString(2, actor);
            ps.setString(3, detailJson);
            ps.setString(4, eventKey);
            ps.executeUpdate();
        }
    }

    /** 写备注审计（action=NOTE，before/after 为 NULL）；只做 INSERT，不更新任何表。 */
    public void insertNoteAudit(Connection c, long incidentId, String actor, String detailJson, String eventKey)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ops_audit_event (incident_id, actor,"
                + " action, before_state, after_state, detail, event_key)"
                + " VALUES (?, ?, 'NOTE', NULL, NULL, ?, ?)")) {
            ps.setLong(1, incidentId);
            ps.setString(2, actor);
            ps.setString(3, detailJson);
            ps.setString(4, eventKey);
            ps.executeUpdate();
        }
    }

    /** 写关单审计（action=CLOSE，before/after 记录来源状态与目标状态）。 */
    public void insertCloseAudit(Connection c, long incidentId, String actor, String beforeState,
                          String detailJson, String eventKey) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ops_audit_event (incident_id, actor,"
                + " action, before_state, after_state, detail, event_key)"
                + " VALUES (?, ?, 'CLOSE', ?, 'CLOSED', ?, ?)")) {
            ps.setLong(1, incidentId);
            ps.setString(2, actor);
            ps.setString(3, beforeState);
            ps.setString(4, detailJson);
            ps.setString(5, eventKey);
            ps.executeUpdate();
        }
    }

    /** 写指派审计（action=ASSIGN，before/after 为 NULL，新旧负责人写 detail）。 */
    public void insertAssignAudit(Connection c, long incidentId, String actor, String detailJson, String eventKey)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ops_audit_event (incident_id, actor,"
                + " action, before_state, after_state, detail, event_key)"
                + " VALUES (?, ?, 'ASSIGN', NULL, NULL, ?, ?)")) {
            ps.setLong(1, incidentId);
            ps.setString(2, actor);
            ps.setString(3, detailJson);
            ps.setString(4, eventKey);
            ps.executeUpdate();
        }
    }

    /** 原子条件更新：只从 4/7 收敛到 6；返回影响行数。 */
    public int closeIncident(Connection c, String incidentNo) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE ops_incident SET status = "
                + CLOSED_STATUS + ", resolved_at = COALESCE(resolved_at, NOW())"
                + " WHERE incident_no = ? AND status IN (" + CLOSE_SOURCE_STATUSES + ")")) {
            ps.setString(1, incidentNo);
            return ps.executeUpdate();
        }
    }

    /**
     * 标记误报：仅活动态（ACTIVE_SET）→ 7 FALSE_POSITIVE，resolved_at 用 COALESCE 保留既有值；
     * 返回影响行数（0 = 非活动态或并发已改，由业务层转 409）。
     */
    public int markFalsePositive(Connection c, String incidentNo) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE ops_incident SET status = "
                + FALSE_POSITIVE_STATUS + ", resolved_at = COALESCE(resolved_at, NOW())"
                + " WHERE incident_no = ? AND status IN " + ACTIVE_SET)) {
            ps.setString(1, incidentNo);
            return ps.executeUpdate();
        }
    }

    /** 写标记误报审计（action=FALSE_POSITIVE，before_state 来源态、after_state=FALSE_POSITIVE）。 */
    public void insertFalsePositiveAudit(Connection c, long incidentId, String actor, String beforeState,
                                         String detailJson, String eventKey) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ops_audit_event (incident_id, actor,"
                + " action, before_state, after_state, detail, event_key)"
                + " VALUES (?, ?, 'FALSE_POSITIVE', ?, 'FALSE_POSITIVE', ?, ?)")) {
            ps.setLong(1, incidentId);
            ps.setString(2, actor);
            ps.setString(3, beforeState);
            ps.setString(4, detailJson);
            ps.setString(5, eventKey);
            ps.executeUpdate();
        }
    }

    /**
     * 同指纹历史误报只读聚合：按事件指纹统计 action='FALSE_POSITIVE' 的审计条数与最近时间。
     * 无历史返回 count=0 / last_at=null；不写库、不屏蔽新事件（09 §3.3）。
     */
    public Map<String, Object> fingerprintFalsePositiveHistory(Connection c, String incidentNo) throws SQLException {
        Map<String, Object> row = queryOne(c, "SELECT COUNT(*) AS cnt, MAX(a.create_time) AS last_at"
                + " FROM ops_audit_event a JOIN ops_incident i ON i.id = a.incident_id"
                + " WHERE a.action = 'FALSE_POSITIVE' AND i.fingerprint ="
                + " (SELECT i2.fingerprint FROM ops_incident i2 WHERE i2.incident_no = ?)", incidentNo);
        Map<String, Object> out = new LinkedHashMap<>();
        long count = row == null || row.get("cnt") == null ? 0L : ((Number) row.get("cnt")).longValue();
        out.put("count", count);
        out.put("last_at", row == null ? null : row.get("last_at"));
        return out;
    }

    public Map<String, Object> latestPlan(Connection c, long incidentId) throws SQLException {
        return queryOne(c, "SELECT id, version, action, risk_level, status,"
                + " approval_eligible, reason, create_time FROM ops_repair_plan WHERE incident_id = ?"
                + " ORDER BY id DESC LIMIT 1", incidentId);
    }

    public Map<String, Object> latestDiagnosis(Connection c, long incidentId) throws SQLException {
        return queryOne(c, "SELECT r.id, r.status, r.create_time, r.finished_at"
                + " FROM ops_diagnosis_run r WHERE r.incident_id = ? AND " + RUN_NOT_DIRECTED_SQL
                + " ORDER BY r.id DESC LIMIT 1", incidentId);
    }

    /** 进行中的诊断/调查运行 id（status 1/2/6）；定向调查发起前用它判断冲突。 */
    public Long activeDiagnosisRunId(Connection c, long incidentId) throws SQLException {
        Map<String, Object> row = queryOne(c, "SELECT id FROM ops_diagnosis_run WHERE incident_id = ?"
                + " AND status IN (1, 2, 6) ORDER BY id LIMIT 1", incidentId);
        return row == null ? null : ((Number) row.get("id")).longValue();
    }

    /**
     * 定向调查运行：在 diagnosis 里预埋 kind=directed_investigation/domain 标记，worker 据此只跑指定域调查员。
     * 列清单与 G-85 的 INSERT 授权一致（trace_id 为 NULL，不伪造 traceparent）。
     */
    public long insertInvestigationRun(Connection c, long incidentId, String markerJson) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ops_diagnosis_run (incident_id, trace_id, diagnosis, queue_deadline_at, convergence_deadline_at)"
                        + " VALUES (?, NULL, ?, DATE_ADD(NOW(), INTERVAL 120 SECOND),"
                        + " DATE_ADD(DATE_ADD(NOW(), INTERVAL 120 SECOND), INTERVAL 5 SECOND))",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, incidentId);
            ps.setString(2, markerJson);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("定向调查建 run 未取得自增 id");
                }
                return keys.getLong(1);
            }
        }
    }

    /** 定向调查发起审计（action=INVESTIGATE，after_state=QUEUED）；只追加不更新。 */
    public void insertInvestigationAudit(Connection c, long incidentId, String actor, String detailJson, String eventKey)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ops_audit_event (incident_id, actor, action, before_state, after_state, detail, event_key)"
                        + " VALUES (?, ?, 'INVESTIGATE', NULL, 'QUEUED', ?, ?)")) {
            ps.setLong(1, incidentId);
            ps.setString(2, actor);
            ps.setString(3, detailJson);
            ps.setString(4, eventKey);
            ps.executeUpdate();
        }
    }

    public List<Map<String, Object>> evidence(Connection c, long incidentId) throws SQLException {
        return query(c, "SELECT e.id, e.source_type, e.reference_id, e.payload,"
                + " e.observed_at, e.collected_by FROM ops_incident_evidence e WHERE e.incident_id = ?"
                + " ORDER BY e.id ASC", incidentId);
    }

    /**
     * 运行步数口径：只数普通诊断事件（event_class = 1），不含账务事件（event_class = 2）。
     * 与全局运行列表（{@link OpsDiagnosisRepository#listRuns}）共用同一段 SQL，避免两处口径漂移。
     */
    public static final String RUN_STEP_COUNT_SQL = "(SELECT COUNT(*) FROM ops_diagnosis_event e"
            + " WHERE e.run_id = r.id AND e.event_class = 1)";

    /** 运行时长口径：finished_at - create_time 的毫秒差；未终态时 finished_at 为 NULL，结果自然为 NULL。 */
    public static final String RUN_DURATION_MS_SQL =
            "TIMESTAMPDIFF(MICROSECOND, r.create_time, r.finished_at) DIV 1000";

    public List<Map<String, Object>> diagnoses(Connection c, long incidentId) throws SQLException {
        return query(c, "SELECT r.id, r.status, r.create_time, r.finished_at,"
                + " r.model_version, " + RUN_STEP_COUNT_SQL + " AS step_count,"
                + " " + RUN_DURATION_MS_SQL + " AS duration_ms"
                + " FROM ops_diagnosis_run r WHERE r.incident_id = ? AND " + RUN_NOT_DIRECTED_SQL
                + " ORDER BY r.id ASC", incidentId);
    }

    public List<Map<String, Object>> audit(Connection c, long incidentId) throws SQLException {
        return query(c, "SELECT a.id, a.actor, a.action, a.before_state, a.after_state,"
                + " a.detail, a.create_time FROM ops_audit_event a WHERE a.incident_id = ?"
                + " ORDER BY a.id ASC", incidentId);
    }

    public Map<String, Object> auditByEventKey(Connection c, String eventKey) throws SQLException {
        return queryOne(c, NOTE_SELECT + " FROM ops_audit_event WHERE event_key = ?", eventKey);
    }

    /** 执行查询，返回以列名小写为键的行。 */
    private static List<Map<String, Object>> query(Connection c, String sql, List<Object> args)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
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
    }

    private static List<Map<String, Object>> query(Connection c, String sql, Object... args)
            throws SQLException {
        List<Object> list = new ArrayList<>();
        for (Object a : args) {
            list.add(a);
        }
        return query(c, sql, list);
    }

    private static Map<String, Object> queryOne(Connection c, String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = query(c, sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 按参数顺序绑定占位符。 */
    private static void bind(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            ps.setObject(i + 1, args.get(i));
        }
    }
}
