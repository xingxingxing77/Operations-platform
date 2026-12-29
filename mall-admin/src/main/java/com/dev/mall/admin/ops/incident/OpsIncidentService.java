package com.dev.mall.admin.ops.incident;

import com.dev.mall.admin.ops.common.OpsViewNormals;
import com.dev.mall.admin.ops.incident.OpsEvidenceDisplay;
import com.dev.mall.admin.ops.incident.OpsIncidentDisplay;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 异常事件接口的业务层（F-P3-4 从 {@code OpsIncidentController} 原样搬出）。
 *
 * <p>负责参数校验、报障归并/重试、备注与关单的幂等和并发判断、六个写口的事务编排、
 * 五个读口的查询编排与结果整形。SQL 在 {@link OpsIncidentRepository}；接口类只留取登录人、
 * 查权限与转交。操作人由接口类拼好传入，本类不调用 {@code StpUtil}/{@code getCurrentUserDto()}。
 *
 * <p>⚠️ 本类不做权限检查，也**只允许 {@code OpsIncidentController} 调用**：它含六个写方法，
 * 调用方必须先过 {@code OpsPermissionChecker.Kind.EXECUTE} 资源位。
 *
 * <p>事务边界与拆分前一致：报障的「事件 + 证据 + 审计」、关单的「条件更新 + 审计」落在同一个
 * 连接、同一个提交点；失败路径先 {@code rollback} 再恢复自动提交（2026-12-13 批后修复），
 * 正常路径的提交点不变。读口按原来的粒度逐查询各开一条连接。
 */
@Service
public class OpsIncidentService {

    private static final Logger LOGGER = LoggerFactory.getLogger("com.dev.mall.admin.ops.incident.OpsIncidentController");

    /** 事件不存在时返回的错误码；下面几个 400 错误码同形，用于把入参校验失败与其它异常区分开。 */
    private static final IErrorCode INCIDENT_NOT_FOUND = new IErrorCode() {
        @Override
        public long getCode() {
            return 404;
        }

        @Override
        public String getMessage() {
            return "INCIDENT_NOT_FOUND";
        }
    };

    private static final IErrorCode TITLE_REQUIRED = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "INCIDENT_TITLE_REQUIRED: title 不能为空";
        }
    };

    private static final IErrorCode NOTE_REQUIRED = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "INCIDENT_NOTE_REQUIRED: note 不能为空";
        }
    };

    private static final IErrorCode REASON_REQUIRED = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "INCIDENT_REASON_REQUIRED: reason 不能为空";
        }
    };

    /** 标记误报的非法原因码：400（09 §3.1）。 */
    private static final IErrorCode FALSE_POSITIVE_REASON_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "FALSE_POSITIVE_REASON_INVALID: reason_code 不在允许枚举内";
        }
    };

    /** 标记误报的说明缺失/超长：400（09 §3.1；去首尾空白后非空且 ≤500 字）。 */
    private static final IErrorCode FALSE_POSITIVE_NOTE_REQUIRED = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "FALSE_POSITIVE_NOTE_REQUIRED: note 必填且不超过 500 字";
        }
    };

    /** 非活动态不可标误报：409（09 §3.1）。 */
    private static final IErrorCode NOT_MARKABLE_FP = new IErrorCode() {
        @Override
        public long getCode() {
            return 409;
        }

        @Override
        public String getMessage() {
            return "INCIDENT_NOT_MARKABLE_FP: 仅活动状态的事件可标记误报";
        }
    };

    /** 标记误报的允许原因码（09 §3.1 五枚举）。 */
    private static final List<String> FALSE_POSITIVE_REASONS = List.of(
            "threshold_sensitive", "data_source_anomaly", "rule_outdated", "duplicate_event", "other");
    /** 说明长度上限（字符数，按去首尾空白后计）。 */
    private static final int FALSE_POSITIVE_NOTE_MAX = 500;

    /** 关单的不可关状态拒绝码：409；不要复用已经表示其他含义的错误码。 */
    private static final IErrorCode NOT_CLOSABLE = new IErrorCode() {
        @Override
        public long getCode() {
            return 409;
        }

        @Override
        public String getMessage() {
            return "INCIDENT_NOT_CLOSABLE: 仅 RESOLVED/FALSE_POSITIVE 可关";
        }
    };

    private static final IErrorCode ORDER_SN_UNRESOLVED = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "INCIDENT_ORDER_SN_UNRESOLVED: order_sn 解析不到订单（归并指纹第二段要的是主键）";
        }
    };

    private static final IErrorCode DOMAIN_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "INCIDENT_DOMAIN_INVALID: domain 只能是 A、B、C、D、E（严格大写）";
        }
    };

    private static final IErrorCode SEVERITY_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "INCIDENT_SEVERITY_INVALID: severity 必须是 1~4 的整数";
        }
    };

    private static final IErrorCode OWNER_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "INCIDENT_OWNER_INVALID: owner_admin_id 必须是整数或 null（缺键/非整数/负数拒绝）";
        }
    };

    private static final IErrorCode OWNER_NOT_FOUND = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "INCIDENT_OWNER_NOT_FOUND: owner_admin_id 在 ums_admin 中不存在";
        }
    };

    private static final IErrorCode INVESTIGATE_DOMAIN_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "INVESTIGATE_DOMAIN_INVALID: domain 只能是 A、B、C、D、E（严格大写）";
        }
    };

    private static final IErrorCode INVESTIGATION_RUN_IN_PROGRESS = new IErrorCode() {
        @Override
        public long getCode() {
            return 409;
        }

        @Override
        public String getMessage() {
            return "INVESTIGATE_RUN_IN_PROGRESS: 该事件已有进行中的诊断或调查运行";
        }
    };

    /**
     * 人工报障的归并指纹占位：文法沿用检测器 {@code mall-ai/app/ops_rules.py#fingerprint}
     * 的 {@code {规则}:{对象主键}:{对象表名}}，只是规则位取固定串 {@code MANUAL}。
     * 这里不自造算法：检测器那套是唯一的指纹来源，人工报障只是把事件放进同一个归并位置。
     */
    private static final String MANUAL_RULE_SLOT = "MANUAL";
    private static final String MANUAL_OBJECT_TABLE = "oms_order";
    /** 人工报障允许显式指定的业务域；大小写严格，只认大写 A~E。 */
    private static final List<String> REPORT_DOMAINS = List.of("A", "B", "C", "D", "E");
    /** 人工报障的事件类型：type 列非空，检测器那一侧的类型来自规则表，人工报障没有规则，因此固定为这一档。 */
    private static final String MANUAL_REPORT_TYPE = "MANUAL_REPORT";
    /** event_key 中文本摘要取多少位十六进制字符：event_key 列上限 128，需给前缀留出余量。 */
    private static final int AUDIT_DIGEST_CHARS = 16;

    /** 事件号文法 {@code INC-{yyyyMMdd}-{8 位 Crockford Base32}}，与检测器生成事件号的形式一致。 */
    private static final String CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DataSource dataSource;
    private final OpsIncidentRepository repository;

    public OpsIncidentService(DataSource dataSource, OpsIncidentRepository repository) {
        this.dataSource = dataSource;
        this.repository = repository;
    }

    /**
     * 事件列表：按状态、严重度、类型、业务域、关键字筛选并分页；pageSize 上限 100 由全局参数校验统一拦截。
     * severity_counts 忽略 severity 筛选（只遵守其余四个条件），用于严重度页签计数。
     */
    public CommonResult<Map<String, Object>> list(
            Integer status, Integer severity, String type, String domain, String keyword,
            Integer pageNum, Integer pageSize) {
        StringBuilder whereOther = new StringBuilder(" WHERE 1 = 1");
        List<Object> argsOther = new ArrayList<>();
        if (status != null) {
            whereOther.append(" AND i.status = ?");
            argsOther.add(status);
        }
        if (type != null && !type.isEmpty()) {
            whereOther.append(" AND i.type = ?");
            argsOther.add(type);
        }
        if (domain != null && !domain.isEmpty()) {
            // 域筛选复用字段的同一条派生表达式；domain 参数区分大小写，调用方需传大写
            whereOther.append(" AND ").append(repository.domainExpressionForAlias()).append(" = ?");
            argsOther.add(domain);
        }
        if (keyword != null && !keyword.isEmpty()) {
            whereOther.append(" AND (i.incident_no LIKE ? OR i.order_sn LIKE ? OR i.title LIKE ?)");
            String like = "%" + keyword + "%";
            argsOther.add(like);
            argsOther.add(like);
            argsOther.add(like);
        }
        StringBuilder whereAll = new StringBuilder(whereOther);
        List<Object> argsAll = new ArrayList<>(argsOther);
        if (severity != null) {
            whereAll.append(" AND i.severity = ?");
            argsAll.add(severity);
        }
        try {
            Long total;
            try (Connection c = dataSource.getConnection()) {
                total = repository.countIncidents(c, whereAll.toString(), argsAll);
            }
            List<Map<String, Object>> rows;
            try (Connection c = dataSource.getConnection()) {
                rows = repository.listIncidents(c, whereAll.toString(), argsAll,
                        pageSize, (pageNum - 1) * pageSize);
            }
            for (Map<String, Object> row : rows) {
                OpsIncidentDisplay.decorate(row);
            }
            Map<String, Long> severityCounts;
            try (Connection c = dataSource.getConnection()) {
                severityCounts = repository.severityCounts(c, whereOther.toString(), argsOther);
            }
            long safeTotal = total == null ? 0L : total;
            Map<String, Object> page = new LinkedHashMap<>();
            page.put("pageNum", pageNum);
            page.put("pageSize", pageSize);
            page.put("total", safeTotal);
            page.put("totalPage", (int) Math.ceil(safeTotal / (double) pageSize));
            page.put("list", rows);
            page.put("severity_counts", severityCounts);
            return CommonResult.success(page);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /**
     * 人工报障：请求体三键 {@code {order_sn, title, description}}，可选 {@code domain}/{@code severity}，
     * 写入一条 source=2 的事件。
     *
     * <p>是否归并到既有事件由数据库判断：按检测器文法填一枚 {@code MANUAL:{订单主键}:oms_order} 指纹，
     * 同一指纹仍在活动状态集合里时，插入会撞唯一键 {@code uk_ops_incident_fp_active}（错误码 1062），
     * 于是回读既有事件并返回 created=false；既有事件的 severity/domain_override 不被新请求覆盖。
     * 若回读不到活动事件（事件刚转终态），重新插入。事件行、一条证据（collected_by=human，承载 description）
     * 和一条 CREATE 审计在同一事务内写入。domain/severity 校验在打开连接前完成。
     */
    public CommonResult<Map<String, Object>> report(Map<String, Object> body, String actor) {
        String orderSn = trimToNull(body == null ? null : body.get("order_sn"));
        String title = trimToNull(body == null ? null : body.get("title"));
        String description = trimToNull(body == null ? null : body.get("description"));
        String domainOverride = trimToNull(body == null ? null : body.get("domain"));
        // 所有参数校验必须排在打开连接之前：拒绝路径（含 order_sn 不存在 + 非法 domain）不碰数据库
        if (title == null) {
            return CommonResult.failed(TITLE_REQUIRED);
        }
        if (domainOverride != null && !REPORT_DOMAINS.contains(domainOverride)) {
            return CommonResult.failed(DOMAIN_INVALID);
        }
        Object rawSeverity = body == null ? null : body.get("severity");
        Integer severity = null;
        if (rawSeverity != null) {
            if (!(rawSeverity instanceof Integer || rawSeverity instanceof Long
                    || rawSeverity instanceof Short || rawSeverity instanceof Byte)) {
                return CommonResult.failed(SEVERITY_INVALID);
            }
            long value = ((Number) rawSeverity).longValue();
            if (value < 1 || value > 4) {
                return CommonResult.failed(SEVERITY_INVALID);
            }
            severity = (int) value;
        }
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> order = repository.orderIdBySn(c, orderSn);
            if (order == null) {
                return CommonResult.failed(ORDER_SN_UNRESOLVED);
            }
            long orderId = ((Number) order.get("id")).longValue();
            String fingerprint = MANUAL_RULE_SLOT + ":" + orderId + ":" + MANUAL_OBJECT_TABLE;

            c.setAutoCommit(false);
            boolean committed = false;
            try {
                SQLIntegrityConstraintViolationException last = null;
                for (int attempt = 0; attempt < 6; attempt++) {
                    String incidentNo = newIncidentNo();
                    try {
                        long incidentId = repository.insertIncident(c, incidentNo, fingerprint,
                                MANUAL_REPORT_TYPE, orderId, orderSn, title, severity, domainOverride);
                        repository.insertEvidence(c, incidentId, MANUAL_OBJECT_TABLE + ":" + orderId,
                                json(evidencePayload(orderSn, title, description)));
                        repository.insertCreateAudit(c, incidentId, actor,
                                json(reportDetail(incidentNo, orderSn, domainOverride, severity)),
                                "incident:" + incidentId + ":CREATE:" + actor + ":manual-report");
                        // 回读放在提交之前：同一连接能看到刚写的事件，回读失败时整笔回滚，不会出现「报失败但已建单」
                        Map<String, Object> data = repository.incidentRow(c, incidentNo);
                        if (data == null) {
                            throw new SQLException("报障回读失败：" + incidentNo);
                        }
                        data.put("created", true);
                        OpsIncidentDisplay.decorate(data);
                        c.commit();
                        committed = true;
                        return CommonResult.success(data);
                    } catch (SQLIntegrityConstraintViolationException dup) {
                        c.rollback();
                        last = dup;
                        String message = dup.getMessage() == null ? "" : dup.getMessage();
                        if (message.contains("uk_ops_incident_fp_active")) {
                            Map<String, Object> winner = repository.activeIncidentByFingerprint(c, fingerprint);
                            if (winner != null) {
                                winner.put("created", false);
                                OpsIncidentDisplay.decorate(winner);
                                return CommonResult.success(winner);
                            }
                            continue; // 该指纹此刻已不在活动状态集合里（事件刚转终态），重试插入
                        }
                        if (!message.contains("uk_ops_incident_no")) {
                            throw dup;
                        }
                    } // 事件号撞唯一键 uk_ops_incident_no 时重新生成；重试次数用尽后如实报错
                }
                LOGGER.error("WRITE_FAILED：事件号重生成超限/归并互斥未收敛", last);
                return CommonResult.failed("WRITE_FAILED：事件号重生成超限/归并互斥未收敛");
            } finally {
                // 没有成功提交过就先撤销：否则 setAutoCommit(true) 会把半截写入当成提交
                if (!committed) {
                    try {
                        c.rollback();
                    } catch (SQLException rollbackError) {
                        LOGGER.error("ROLLBACK_FAILED（ops 事件面，详见服务端日志）", rollbackError);
                    }
                }
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("WRITE_FAILED");
        }
    }

    private static Map<String, Object> evidencePayload(String orderSn, String title, String description) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_sn", orderSn);
        payload.put("title", title);
        payload.put("description", description);
        // Q-P2：证据落盘即带人话摘要（优先按说明；没有说明用标题），旧字段全部保留
        payload.put("summary", description == null ? title : title + "：" + description);
        return payload;
    }

    private static Map<String, Object> reportDetail(String incidentNo, String orderSn,
                                                    String domainOverride, Integer severity) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("incident_no", incidentNo);
        detail.put("order_sn", orderSn);
        detail.put("trigger", "POST /ops/incidents");
        if (domainOverride != null) {
            detail.put("domain", domainOverride);
        }
        if (severity != null) {
            detail.put("severity", severity);
        }
        return detail;
    }

    /**
     * 处理备注：请求体只有 {@code {note}}，写入一条 action=NOTE 的审计记录，不改动业务表。
     *
     * <p>event_key 文法为 {@code {对象}:{id}:{动作}:{操作人}:{判别项}}，判别项是备注文本的摘要；
     * 同一条备注重放会撞唯一键 uk_ops_audit_event_key，此时回读既有行并返回 duplicate=true。
     */
    public CommonResult<Map<String, Object>> note(String incidentNo, Map<String, Object> body, String actor) {
        String note = trimToNull(body == null ? null : body.get("note"));
        if (note == null) {
            return CommonResult.failed(NOTE_REQUIRED);
        }
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> incident = repository.incidentIdByNo(c, incidentNo);
            if (incident == null) {
                return CommonResult.failed(INCIDENT_NOT_FOUND);
            }
            long incidentId = ((Number) incident.get("id")).longValue();
            String eventKey = "incident:" + incidentId + ":NOTE:" + actor + ":" + textDigest(note);
            boolean duplicate;
            try {
                repository.insertNoteAudit(c, incidentId, actor,
                        json(noteDetail(incidentNo, note)), eventKey);
                duplicate = false;
            } catch (SQLIntegrityConstraintViolationException dup) {
                String message = dup.getMessage() == null ? "" : dup.getMessage();
                if (!message.contains("uk_ops_audit_event_key")) {
                    throw dup;
                }
                duplicate = true; // 同一条备注重放，审计只保留一行，回读既有那条
            }
            Map<String, Object> row = repository.auditByEventKey(c, eventKey);
            if (row == null) {
                throw new SQLException("备注回读失败：" + eventKey);
            }
            row.put("incident_no", incidentNo);
            row.put("duplicate", duplicate);
            return CommonResult.success(row);
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("WRITE_FAILED");
        }
    }

    private static Map<String, Object> noteDetail(String incidentNo, String note) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("incident_no", incidentNo);
        detail.put("note", note);
        detail.put("trigger", "POST /ops/incidents/" + incidentNo + "/notes");
        return detail;
    }

    /**
     * 关单：请求体只有 {@code {reason}}，目标状态固定为 6 CLOSED，合法来源只有 4 RESOLVED 与 7 FALSE_POSITIVE。
     *
     * <p>并发判定依赖一条原子的条件更新：影响行数为 0 就返回 409。之前的查询只用来区分 404、
     * 给出当前状态、记录审计的 before_state，不用它当写入前的判断。只更新 status 与 resolved_at 两列；
     * resolved_at 用 {@code COALESCE(resolved_at, NOW())}，已有值保留。
     */
    public CommonResult<Map<String, Object>> close(String incidentNo, Map<String, Object> body, String actor) {
        String reason = trimToNull(body == null ? null : body.get("reason"));
        if (reason == null) {
            return CommonResult.failed(REASON_REQUIRED);
        }
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            boolean committed = false;
            try {
                Map<String, Object> incident = repository.incidentIdAndStatus(c, incidentNo);
                if (incident == null) {
                    c.rollback();
                    return CommonResult.failed(INCIDENT_NOT_FOUND);
                }
                long incidentId = ((Number) incident.get("id")).longValue();
                int current = ((Number) incident.get("status")).intValue();
                if (!closableFrom(current)) {
                    c.rollback();
                    return CommonResult.failed(NOT_CLOSABLE,
                            NOT_CLOSABLE.getMessage() + "（当前状态 " + stateName(current) + "）");
                }
                int updated = repository.closeIncident(c, incidentNo);
                if (updated == 0) {
                    c.rollback();
                    return CommonResult.failed(NOT_CLOSABLE,
                            NOT_CLOSABLE.getMessage() + "（并发：读取后事件状态已改变）");
                }
                String eventKey = "incident:" + incidentId + ":CLOSE:" + actor + ":" + textDigest(reason);
                try {
                    repository.insertCloseAudit(c, incidentId, actor, stateName(current),
                            json(closeDetail(incidentNo, reason)), eventKey);
                } catch (SQLIntegrityConstraintViolationException dup) {
                    String message = dup.getMessage() == null ? "" : dup.getMessage();
                    if (!message.contains("uk_ops_audit_event_key")) {
                        throw dup;
                    }
                    // 同一操作人、同一理由的关单重放，审计只保留一行（事件已在本事务内收敛到 CLOSED）
                }
                // 回读放在提交之前：同一连接能看到刚写的状态，回读失败时整笔回滚，不会出现「报失败但已关单」
                Map<String, Object> row = repository.incidentRow(c, incidentNo);
                if (row == null) {
                    throw new SQLException("关单回读失败：" + incidentNo);
                }
                OpsIncidentDisplay.decorate(row);
                c.commit();
                committed = true;
                return CommonResult.success(row);
            } finally {
                // 没有成功提交过就先撤销：否则 setAutoCommit(true) 会把半截写入当成提交
                if (!committed) {
                    try {
                        c.rollback();
                    } catch (SQLException rollbackError) {
                        LOGGER.error("ROLLBACK_FAILED（ops 事件面，详见服务端日志）", rollbackError);
                    }
                }
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("WRITE_FAILED");
        }
    }

    private static Map<String, Object> closeDetail(String incidentNo, String reason) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("incident_no", incidentNo);
        detail.put("reason", reason);
        detail.put("trigger", "POST /ops/incidents/" + incidentNo + "/close");
        return detail;
    }

    /**
     * 标记误报（AG-P1 人工治理，细则见 09 §3）：
     * 仅活动态（1/2/3/5）→ 7 FALSE_POSITIVE，写一条 action=FALSE_POSITIVE 审计（event_key 幂等），
     * 不可撤销。非活动态 409、非法原因/空说明/超长 400、未知事件 404。
     *
     * <p>参数校验在打开连接之前完成；并发判定依赖原子条件更新（影响行数 0 即 409）。
     * 同 actor + 原因 + 说明的重放（状态已是 7 且同 event_key 审计命中）幂等返回当前行；
     * 活动态写审计撞唯一键时按同 key 审计回读确认存在才吞，否则走 WRITE_FAILED。
     */
    public CommonResult<Map<String, Object>> markFalsePositive(String incidentNo, Map<String, Object> body, String actor) {
        String reasonCode = trimToNull(body == null ? null : body.get("reason_code"));
        String note = trimToNull(body == null ? null : body.get("note"));
        if (reasonCode == null || !FALSE_POSITIVE_REASONS.contains(reasonCode)) {
            return CommonResult.failed(FALSE_POSITIVE_REASON_INVALID);
        }
        if (note == null || note.length() > FALSE_POSITIVE_NOTE_MAX) {
            return CommonResult.failed(FALSE_POSITIVE_NOTE_REQUIRED);
        }
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            boolean committed = false;
            try {
                Map<String, Object> incident = repository.incidentIdAndStatus(c, incidentNo);
                if (incident == null) {
                    c.rollback();
                    return CommonResult.failed(INCIDENT_NOT_FOUND);
                }
                long incidentId = ((Number) incident.get("id")).longValue();
                int current = ((Number) incident.get("status")).intValue();
                String eventKey = "incident:" + incidentId + ":FALSE_POSITIVE:" + actor + ":"
                        + textDigest(reasonCode + "|" + note);
                // 终态 7 先认幂等：同一 actor + 原因 + 说明重放时，首轮已把状态收敛到 7，
                // 这里必须先按同 key 查审计命中再返回当前行，否则重放会被状态门挡成 409（幂等分支永远到不了）。
                if (current == 7) {
                    if (repository.auditByEventKey(c, eventKey) == null) {
                        c.rollback();
                        return CommonResult.failed(NOT_MARKABLE_FP,
                                NOT_MARKABLE_FP.getMessage() + "（当前状态 " + stateName(current) + "）");
                    }
                    Map<String, Object> row = repository.incidentRow(c, incidentNo);
                    if (row == null) {
                        throw new SQLException("标记误报幂等回读失败：" + incidentNo);
                    }
                    OpsIncidentDisplay.decorate(row);
                    c.commit();
                    committed = true;
                    return CommonResult.success(row);
                }
                if (!activeStatus(current)) {
                    c.rollback();
                    return CommonResult.failed(NOT_MARKABLE_FP,
                            NOT_MARKABLE_FP.getMessage() + "（当前状态 " + stateName(current) + "）");
                }
                int updated = repository.markFalsePositive(c, incidentNo);
                if (updated == 0) {
                    c.rollback();
                    return CommonResult.failed(NOT_MARKABLE_FP,
                            NOT_MARKABLE_FP.getMessage() + "（并发：读取后事件状态已改变）");
                }
                try {
                    repository.insertFalsePositiveAudit(c, incidentId, actor, stateName(current),
                            json(falsePositiveDetail(incidentNo, reasonCode, note)), eventKey);
                } catch (SQLIntegrityConstraintViolationException dup) {
                    String message = dup.getMessage() == null ? "" : dup.getMessage();
                    if (!message.contains("uk_ops_audit_event_key")) {
                        throw dup;
                    }
                    // 对齐 assign：只有同 key 审计确实存在才是重放，否则不能把别的唯一键冲突吞成成功
                    if (repository.auditByEventKey(c, eventKey) == null) {
                        throw new SQLException("标记误报审计回读失败：" + eventKey);
                    }
                }
                Map<String, Object> row = repository.incidentRow(c, incidentNo);
                if (row == null) {
                    throw new SQLException("标记误报回读失败：" + incidentNo);
                }
                OpsIncidentDisplay.decorate(row);
                c.commit();
                committed = true;
                return CommonResult.success(row);
            } finally {
                // 没有成功提交过就先撤销：否则 setAutoCommit(true) 会把半截写入当成提交
                if (!committed) {
                    try {
                        c.rollback();
                    } catch (SQLException rollbackError) {
                        LOGGER.error("ROLLBACK_FAILED（ops 事件面，详见服务端日志）", rollbackError);
                    }
                }
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("WRITE_FAILED");
        }
    }

    private static Map<String, Object> falsePositiveDetail(String incidentNo, String reasonCode, String note) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("incident_no", incidentNo);
        detail.put("reason_code", reasonCode);
        detail.put("note", note);
        detail.put("trigger", "POST /ops/incidents/" + incidentNo + "/false-positive");
        return detail;
    }

    /** 标记误报的合法来源状态：与仓库 ACTIVE_SET 一致（1 OPEN / 2 IN_PROGRESS / 3 WAITING_REPAIR / 5 ESCALATED）。 */
    private static boolean activeStatus(int status) {
        return status == 1 || status == 2 || status == 3 || status == 5;
    }

    /**
     * 指派事件负责人：请求体只认 {@code owner_admin_id}（整数或 null，null 取消指派）。
     *
     * <p>同一连接开事务先锁事件行（{@code FOR UPDATE}），目标与当前相同则 no-op（不 UPDATE、不写审计）；
     * 不同则校验目标账号存在、只更新 owner_admin_id 一列、写一条 action=ASSIGN 审计，提交前回读整行。
     * 审计 event_key 带 transition 摘要：同一 transition 重放撞 uk_ops_audit_event_key 时不重复入账，
     * 返回 duplicate=true。
     */
    public CommonResult<Map<String, Object>> assign(String incidentNo, Map<String, Object> body, String actor) {
        if (body == null || !body.containsKey("owner_admin_id")) {
            return CommonResult.failed(OWNER_INVALID);
        }
        Object rawOwner = body.get("owner_admin_id");
        Long targetOwner;
        if (rawOwner == null) {
            targetOwner = null;
        } else if (rawOwner instanceof Integer || rawOwner instanceof Long
                || rawOwner instanceof Short || rawOwner instanceof Byte) {
            long value = ((Number) rawOwner).longValue();
            if (value < 0) {
                return CommonResult.failed(OWNER_INVALID);
            }
            targetOwner = value;
        } else {
            return CommonResult.failed(OWNER_INVALID);
        }
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            boolean committed = false;
            try {
                Map<String, Object> locked = repository.lockIncidentOwner(c, incidentNo);
                if (locked == null) {
                    c.rollback();
                    return CommonResult.failed(INCIDENT_NOT_FOUND);
                }
                long incidentId = ((Number) locked.get("id")).longValue();
                Long previousOwner = locked.get("owner_admin_id") == null ? null
                        : ((Number) locked.get("owner_admin_id")).longValue();
                if (Objects.equals(previousOwner, targetOwner)) {
                    Map<String, Object> row = repository.incidentRow(c, incidentNo);
                    if (row == null) {
                        throw new SQLException("指派回读失败：" + incidentNo);
                    }
                    row.put("changed", false);
                    row.put("duplicate", false);
                    OpsIncidentDisplay.decorate(row);
                    c.commit();
                    committed = true;
                    return CommonResult.success(row);
                }
                if (targetOwner != null && repository.adminById(c, targetOwner) == null) {
                    c.rollback();
                    return CommonResult.failed(OWNER_NOT_FOUND);
                }
                int updated = repository.updateIncidentOwner(c, incidentNo, targetOwner);
                if (updated != 1) {
                    throw new SQLException("指派更新未命中：" + incidentNo);
                }
                String transition = ownerKey(previousOwner) + "->" + ownerKey(targetOwner);
                String eventKey = "incident:" + incidentId + ":ASSIGN:" + actor + ":" + textDigest(transition);
                boolean duplicate = false;
                try {
                    repository.insertAssignAudit(c, incidentId, actor,
                            json(assignDetail(incidentNo, previousOwner, targetOwner)), eventKey);
                } catch (SQLIntegrityConstraintViolationException dup) {
                    String message = dup.getMessage() == null ? "" : dup.getMessage();
                    if (!message.contains("uk_ops_audit_event_key")) {
                        throw dup;
                    }
                    if (repository.auditByEventKey(c, eventKey) == null) {
                        throw new SQLException("指派审计回读失败：" + eventKey);
                    }
                    duplicate = true;
                }
                Map<String, Object> row = repository.incidentRow(c, incidentNo);
                if (row == null) {
                    throw new SQLException("指派回读失败：" + incidentNo);
                }
                row.put("changed", true);
                row.put("duplicate", duplicate);
                OpsIncidentDisplay.decorate(row);
                c.commit();
                committed = true;
                return CommonResult.success(row);
            } finally {
                // 没有成功提交过就先撤销：否则 setAutoCommit(true) 会把半截写入当成提交
                if (!committed) {
                    try {
                        c.rollback();
                    } catch (SQLException rollbackError) {
                        LOGGER.error("ROLLBACK_FAILED（ops 事件面，详见服务端日志）", rollbackError);
                    }
                }
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("WRITE_FAILED");
        }
    }

    private static Map<String, Object> assignDetail(String incidentNo, Long previousOwner, Long targetOwner) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("incident_no", incidentNo);
        detail.put("owner_admin_id", targetOwner);
        detail.put("previous_owner_admin_id", previousOwner);
        detail.put("trigger", "POST /ops/incidents/" + incidentNo + "/assign");
        return detail;
    }

    private static String ownerKey(Long ownerAdminId) {
        return ownerAdminId == null ? "null" : String.valueOf(ownerAdminId);
    }

    /**
     * 定向调查（Q-P3）：只对指定业务域发起一次单域调查，用于已有结论后补某侧证据。
     *
     * <p>事务内写一条 ops_diagnosis_run（diagnosis 预埋 kind=directed_investigation/domain 标记，
     * 由 worker 只跑指定域调查员、不触发整套诊断、不审批不执行、不改修复计划状态），并写一条
     * action=INVESTIGATE 审计；同一事件有进行中的诊断/调查运行时返回 409 冲突。
     * 业务校验（domain、事件存在、无活动运行）全部在打开写事务前/事务内读后判定。
     */
    public ResponseEntity<CommonResult<Map<String, Object>>> investigate(
            String incidentNo, Map<String, Object> body, String actor) {
        Object rawDomain = body == null ? null : body.get("domain");
        if (!(rawDomain instanceof String) || !REPORT_DOMAINS.contains(rawDomain)) {
            return ResponseEntity.ok(CommonResult.failed(INVESTIGATE_DOMAIN_INVALID));
        }
        String domain = (String) rawDomain;
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> incident = repository.incidentIdByNo(c, incidentNo);
            if (incident == null) {
                return ResponseEntity.ok(CommonResult.failed(INCIDENT_NOT_FOUND));
            }
            long incidentId = ((Number) incident.get("id")).longValue();
            if (repository.activeDiagnosisRunId(c, incidentId) != null) {
                return ResponseEntity.ok(CommonResult.failed(INVESTIGATION_RUN_IN_PROGRESS));
            }
            c.setAutoCommit(false);
            boolean committed = false;
            try {
                Map<String, Object> marker = new LinkedHashMap<>();
                marker.put("kind", "directed_investigation");
                marker.put("domain", domain);
                long runId = repository.insertInvestigationRun(c, incidentId, json(marker));
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("incident_no", incidentNo);
                detail.put("run_id", runId);
                detail.put("domain", domain);
                detail.put("trigger", "POST /ops/incidents/" + incidentNo + "/investigate");
                repository.insertInvestigationAudit(c, incidentId, actor, json(detail),
                        "incident:" + incidentId + ":INVESTIGATE:" + runId);
                c.commit();
                committed = true;
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("run_id", runId);
                data.put("status", "QUEUED");
                data.put("domain", domain);
                data.put("poll_url", "/ops/diagnoses/" + runId);
                return ResponseEntity.status(HttpStatus.ACCEPTED)
                        .header("Location", "/ops/diagnoses/" + runId)
                        .body(CommonResult.success(data));
            } catch (SQLIntegrityConstraintViolationException dup) {
                c.rollback();
                String message = dup.getMessage() == null ? "" : dup.getMessage();
                if (message.contains("uk_ops_run_active")) {
                    return ResponseEntity.ok(CommonResult.failed(INVESTIGATION_RUN_IN_PROGRESS));
                }
                throw dup;
            } finally {
                if (!committed) {
                    try {
                        c.rollback();
                    } catch (SQLException rollbackError) {
                        LOGGER.error("ROLLBACK_FAILED（ops 事件面，详见服务端日志）", rollbackError);
                    }
                }
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 事件面，详见服务端日志）", e);
            return ResponseEntity.ok(CommonResult.failed("WRITE_FAILED"));
        }
    }

    /** 事件详情：事件本身，加上最新一版修复计划和最新一次诊断的摘要。三段各自开连接，照拆分前的粒度。 */
    public CommonResult<Map<String, Object>> detail(String incidentNo) {
        try {
            Map<String, Object> incident;
            try (Connection c = dataSource.getConnection()) {
                incident = repository.incidentWithDomain(c, incidentNo);
            }
            if (incident == null) {
                return CommonResult.failed(INCIDENT_NOT_FOUND);
            }
            long incidentId = ((Number) incident.get("id")).longValue();
            Map<String, Object> latestPlan;
            try (Connection c = dataSource.getConnection()) {
                latestPlan = repository.latestPlan(c, incidentId);
            }
            Map<String, Object> latestDiagnosis;
            try (Connection c = dataSource.getConnection()) {
                latestDiagnosis = repository.latestDiagnosis(c, incidentId);
            }
            if (incident.get("plan_status") == null && latestPlan != null) {
                incident.put("plan_status", latestPlan.get("status"));
            }
            if (incident.get("latest_run_status") == null && latestDiagnosis != null) {
                incident.put("latest_run_status", latestDiagnosis.get("status"));
            }
            // 同指纹历史只是只读提示：查询失败不应拖垮事件主数据，失败只记日志并省略该字段
            try {
                Map<String, Object> fpHistory;
                try (Connection c = dataSource.getConnection()) {
                    fpHistory = repository.fingerprintFalsePositiveHistory(c, incidentNo);
                }
                if (fpHistory != null && !fpHistory.isEmpty()) {
                    incident.put("fingerprint_false_positive_history", fpHistory);
                }
            } catch (SQLException historyError) {
                LOGGER.warn("同指纹历史误报聚合读取失败，已省略该字段", historyError);
            }
            OpsIncidentDisplay.decorate(incident);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("incident", incident);
            data.put("latest_plan", latestPlan);
            data.put("latest_diagnosis", latestDiagnosis);
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 证据列表，payload 全量返回；kind 由 source_type 派生。 */
    public CommonResult<List<Map<String, Object>>> evidence(String incidentNo) {
        try {
            Long incidentId = incidentId(incidentNo);
            if (incidentId == null) {
                return CommonResult.failed(INCIDENT_NOT_FOUND);
            }
            List<Map<String, Object>> rows;
            try (Connection c = dataSource.getConnection()) {
                rows = repository.evidence(c, incidentId);
            }
            for (Map<String, Object> row : rows) {
                row.put("kind", OpsViewNormals.kindOf(row.get("source_type")));
                OpsEvidenceDisplay.decorate(row);
            }
            return CommonResult.success(rows);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 诊断运行列表。 */
    public CommonResult<List<Map<String, Object>>> diagnoses(String incidentNo) {
        try {
            Long incidentId = incidentId(incidentNo);
            if (incidentId == null) {
                return CommonResult.failed(INCIDENT_NOT_FOUND);
            }
            try (Connection c = dataSource.getConnection()) {
                return CommonResult.success(repository.diagnoses(c, incidentId));
            }
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 审计轨迹（只增不改的 ops_audit_event 记录流）。 */
    public CommonResult<List<Map<String, Object>>> audit(String incidentNo) {
        try {
            Long incidentId = incidentId(incidentNo);
            if (incidentId == null) {
                return CommonResult.failed(INCIDENT_NOT_FOUND);
            }
            try (Connection c = dataSource.getConnection()) {
                return CommonResult.success(repository.audit(c, incidentId));
            }
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 公共的按事件读取的第一步：按事件号解析事件 id；不存在返回 null。 */
    private Long incidentId(String incidentNo) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> incident = repository.incidentIdByNo(c, incidentNo);
            return incident == null ? null : ((Number) incident.get("id")).longValue();
        }
    }

    /** 目标状态 6 CLOSED 的合法来源；将来新增目标状态时按各自的来源单独判断。 */
    private static boolean closableFrom(int status) {
        return status == 4 || status == 7;
    }

    /** 事件状态码转状态名（⛔ 与诊断运行状态名合并：6 在这里是 CLOSED，在诊断里是 CANCELLING）。 */
    private static String stateName(int status) {
        switch (status) {
            case 1:
                return "OPEN";
            case 2:
                return "IN_PROGRESS";
            case 3:
                return "WAITING_REPAIR";
            case 4:
                return "RESOLVED";
            case 5:
                return "ESCALATED";
            case 6:
                return "CLOSED";
            case 7:
                return "FALSE_POSITIVE";
            default:
                return "UNKNOWN(" + status + ")";
        }
    }

    /** 判别项取文本 SHA-256 的前 16 位十六进制字符；确定性保证重放得到同一个 event_key。 */
    private static String textDigest(String text) throws SQLException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(AUDIT_DIGEST_CHARS);
            for (byte b : hash) {
                if (hex.length() == AUDIT_DIGEST_CHARS) {
                    break;
                }
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new SQLException("SHA-256 不可用：" + e.getMessage(), e);
        }
    }

    /** 生成事件号；唯一性由唯一键 uk_ops_incident_no 兜底，撞号由调用方重试。 */
    private static String newIncidentNo() {
        StringBuilder code = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            code.append(CROCKFORD.charAt(RANDOM.nextInt(CROCKFORD.length())));
        }
        return "INC-" + LocalDate.now().format(DAY) + "-" + code;
    }

    private static String trimToNull(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    /** 把 Map 序列化成 JSON 文本；序列化失败转成 SQLException，由外层统一按写入失败处理。 */
    private static String json(Map<String, Object> value) throws SQLException {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("JSON 序列化失败：" + e.getMessage(), e);
        }
    }
}
