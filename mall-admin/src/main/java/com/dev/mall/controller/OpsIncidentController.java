package com.dev.mall.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;

import cn.dev33.satoken.stp.StpUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MallOps 异常事件面（04 §A2；F2 事件线消费）。
 *
 * <p>五个读口：列表（筛选 + 分页）/ 详情（主卡 + 最新计划/诊断摘要）/ 证据 / 诊断 / 审计。
 * 两枚写口 {@code POST /ops/incidents}（人工报障）与 {@code POST /ops/incidents/{no}/notes}（处理备注），
 * 逐字对应卡 M13 的第一、二枚（MO-D104-{@code WO-2.2}/{@code WO-2.3}）；关单（{@code /close}）在 {@code WO-2.4}。
 *
 * <p>ops_* 表无 MBG 映射 ⇒ 裸 JDBC（值一律走占位符；WHERE 片段是静态字符串）。
 * 写口的列清单逐字 = {@code document/sql/upgrade-ops-user.sql} 的 <b>G-41</b>（列级 INSERT 授权面），
 * ⛔ 多一列就 1143 —— {@code status}/{@code severity}/{@code detect_count} 都不在里面，前两者取 DDL 默认。
 *
 * <p>整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}：门控关闭 ⇒ 路由不注册（404 语义）。
 */
@Controller
@Hidden
@Tag(name = "OpsIncidentController", description = "MallOps 异常事件接口")
@RequestMapping("/ops/incidents")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsIncidentController {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpsIncidentController.class);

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

    /** 关单的不可关态拒绝码（WO-9 那一族的第一枚 409；⛔ 复用已表示别的含义的码） */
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

    /**
     * 人工轨的归并指纹占位：文法逐字沿用检测器 {@code mall-ai/app/ops_rules.py#fingerprint}
     * 的 {@code {rule}:{对象主键}:{对象表名}}，只是 rule 位取固定串 {@code MANUAL}。
     * 本类⛔ 不自造算法 —— 检测器那套是唯一的指纹真源，人工报障只是往同一口坑位里再放一个键名。
     */
    private static final String MANUAL_RULE_SLOT = "MANUAL";
    private static final String MANUAL_OBJECT_TABLE = "oms_order";
    /** 人工报障的事件类型（type 列 NOT NULL；检测器那侧的类型来自规则表，人工轨没有规则 ⇒ 固定一档） */
    private static final String MANUAL_REPORT_TYPE = "MANUAL_REPORT";
    /** 活动集（03 §4.2 v1.12：ESCALATED 计入）——与 {@code fingerprint_active} 生成列同口径 */
    private static final String ACTIVE_SET = "(1, 2, 3, 5)";
    /**
     * MO-D104-WO-5：业务域（A~E）**读取时派生**，零 DDL、零第二份 type→domain 表 ——
     * 真源是检测器的规则 id（指纹文法 `{rule_id}:{对象主键}:{对象表名}`，`A1:`/`B3:`… 的首字母就是域）；
     * 人工报障的 rule 位固定 `MANUAL`（订单域 A）。⛔ 改库加 domain 列（03 §3.1 无此列，改了就是两份真值）。
     */
    private static final String DOMAIN_EXPR = "CASE WHEN fingerprint LIKE 'MANUAL:%' THEN 'A'"
            + " WHEN LEFT(fingerprint, 1) IN ('A', 'B', 'C', 'D', 'E') THEN LEFT(fingerprint, 1)"
            + " ELSE 'UNKNOWN' END";

    /** 写口回读的列 = {@code list} 的 IncidentVo 那九键（04 §A2；⛔ 把裸表全列当契约吐给前端） */
    private static final String INCIDENT_SELECT = "SELECT incident_no, type, severity, status, title, order_sn,"
            + " detected_at, last_seen_at, detect_count, " + DOMAIN_EXPR + " AS domain";

    /** 备注口回读的列 = {@code audit} 面那七键（⛔ 吐裸表全列） */
    private static final String NOTE_SELECT = "SELECT id, actor, action, before_state, after_state, detail,"
            + " create_time";
    /** {@code event_key} 判别项取文本摘要的位数（列上限 128，留足前缀余量） */
    private static final int AUDIT_DIGEST_CHARS = 16;

    /**
     * 关单的合法来源 = 目标态 6 CLOSED 那一行的「按目标态各自来源」（03 §4.1）。
     * body 只有 {@code reason}（04 §A2）⇒ 目标态不可由请求体选，本口唯一目标态 = CLOSED；
     * 来源集逐字 = §A2「仅 RESOLVED/FALSE_POSITIVE 可关」。⛔ 拿一个 if 罩住别的目标态。
     */
    private static final String CLOSE_SOURCE_STATUSES = "4, 7";
    private static final int CLOSED_STATUS = 6;
    /** 活动态集合已在 {@link #ACTIVE_SET}；关单是终态之间的人工收敛（4/7 ⇒ 6），不碰指纹活跃坑 */

    /** 事件号文法 {@code INC-{yyyyMMdd}-{8 位 Crockford Base32}}（决策 1.1，与检测器 new_incident_no 同形） */
    private static final String CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private DataSource dataSource;

    /** 事件列表：按状态/严重度/类型/关键字筛选 + 分页（pageSize 上界由统一守卫拦在 100） */
    @Operation(summary = "异常事件列表（筛选 + 分页）")
    @RequestMapping(value = "", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<Map<String, Object>>> list(
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "severity", required = false) Integer severity,
            @RequestParam(value = "type", required = false) String type,
            @RequestParam(value = "domain", required = false) String domain,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "20") Integer pageSize) {
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (status != null) {
            where.append(" AND i.status = ?");
            args.add(status);
        }
        if (severity != null) {
            where.append(" AND i.severity = ?");
            args.add(severity);
        }
        if (type != null && !type.isEmpty()) {
            where.append(" AND i.type = ?");
            args.add(type);
        }
        if (domain != null && !domain.isEmpty()) {
            // 域筛选与字段同一条派生表达式（A~E / UNKNOWN；大小写按调用方原样，契约要求大写）
            where.append(" AND ").append(DOMAIN_EXPR.replace("fingerprint", "i.fingerprint")).append(" = ?");
            args.add(domain);
        }
        if (keyword != null && !keyword.isEmpty()) {
            where.append(" AND (i.incident_no LIKE ? OR i.order_sn LIKE ? OR i.title LIKE ?)");
            String like = "%" + keyword + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
        try {
            Long total = jdbcScalar("SELECT COUNT(*) FROM ops_incident i" + where, args);
            List<Object> pageArgs = new ArrayList<>(args);
            pageArgs.add(pageSize);
            pageArgs.add((pageNum - 1) * pageSize);
            List<Map<String, Object>> rows = jdbcQuery(
                    "SELECT i.incident_no, i.type, i.severity, i.status, i.title, i.order_sn,"
                            + " i.detected_at, i.last_seen_at, i.detect_count, "
                            + DOMAIN_EXPR.replace("fingerprint", "i.fingerprint") + " AS domain,"
                            + " (SELECT p.status FROM ops_repair_plan p WHERE p.incident_id = i.id"
                            + "  AND p.plan_active IS NOT NULL ORDER BY p.id DESC LIMIT 1) AS plan_status"
                            + " FROM ops_incident i" + where + " ORDER BY i.id DESC LIMIT ? OFFSET ?",
                    pageArgs);
            CommonPage<Map<String, Object>> page = new CommonPage<>();
            page.setPageNum(pageNum);
            page.setPageSize(pageSize);
            page.setTotal(total == null ? 0L : total);
            page.setTotalPage((int) Math.ceil((total == null ? 0L : total) / (double) pageSize));
            page.setList(rows);
            return CommonResult.success(page);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /**
     * 人工报障（04 §A2，卡 M13）：body 三枚键 {@code {order_sn, title, description}} ⇒ 落 {@code source=2} 的事件。
     *
     * <p><b>归并不由本口算，由数据库算</b>：本口按检测器文法填一枚 {@code MANUAL:{订单主键}:oms_order} 指纹，
     * 同指纹还在活动集里 ⇒ INSERT 撞 {@code uk_ops_incident_fp_active}（1062）⇒ 读回落既有事件
     * （{@code created=false}），⛔ 新建第二行；那条已终态 ⇒ 生成列已是 NULL，插入天然成功 ⇒ 新事件。
     * 归并分支<b>只读不写</b>：mall-admin 的 {@code ops_writer_admin} 只有 {@code UPDATE(status, resolved_at)}，
     * {@code last_seen_at}/{@code detect_count} 的补计授权在检测器账号（G-21）那侧 ⇒ 本口碰不到那两列。
     *
     * <p>三件事同事务：事件行 + 一条证据（{@code collected_by=human}，接住 description）
     * + 一条 CREATE 审计（actor <b>只</b>从 Sa-Token 会话取，⛔ 采信请求体自报身份）。
     */
    @Operation(summary = "人工报障（source=2；同指纹活动态归并回既有事件）")
    @RequestMapping(value = "", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> report(@RequestBody(required = false) Map<String, Object> body) {
        String orderSn = trimToNull(body == null ? null : body.get("order_sn"));
        String title = trimToNull(body == null ? null : body.get("title"));
        String description = trimToNull(body == null ? null : body.get("description"));
        if (title == null) {
            return CommonResult.failed(TITLE_REQUIRED);
        }
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> order = jdbcOne(c,
                    "SELECT id FROM oms_order WHERE order_sn = ? ORDER BY id LIMIT 1", orderSn);
            if (order == null) {
                return CommonResult.failed(ORDER_SN_UNRESOLVED);
            }
            long orderId = ((Number) order.get("id")).longValue();
            String fingerprint = MANUAL_RULE_SLOT + ":" + orderId + ":" + MANUAL_OBJECT_TABLE;

            c.setAutoCommit(false);
            try {
                SQLIntegrityConstraintViolationException last = null;
                for (int attempt = 0; attempt < 6; attempt++) {
                    String incidentNo = newIncidentNo();
                    try {
                        long incidentId = insertIncident(c, incidentNo, fingerprint, orderId, orderSn, title);
                        insertReportEvidence(c, incidentId, orderId, orderSn, title, description);
                        insertReportAudit(c, incidentId, incidentNo, orderSn);
                        c.commit();
                        Map<String, Object> data = incidentRow(c, incidentNo);
                        data.put("created", true);
                        return CommonResult.success(data);
                    } catch (SQLIntegrityConstraintViolationException dup) {
                        c.rollback();
                        last = dup;
                        String message = dup.getMessage() == null ? "" : dup.getMessage();
                        if (message.contains("uk_ops_incident_fp_active")) {
                            Map<String, Object> winner = jdbcOne(c, INCIDENT_SELECT + " FROM ops_incident"
                                    + " WHERE fingerprint = ? AND status IN " + ACTIVE_SET + " LIMIT 1", fingerprint);
                            if (winner != null) {
                                winner.put("created", false);
                                return CommonResult.success(winner);
                            }
                            continue; // 活动坑恰在此刻被让出（转终态）⇒ 重试插入
                        }
                        if (!message.contains("uk_ops_incident_no")) {
                            throw dup;
                        }
                    } // 事件号撞 uk_ops_incident_no ⇒ 重生成（决策 1.1：≤5 次后如实报错）
                }
                LOGGER.error("WRITE_FAILED：事件号重生成超限/归并互斥未收敛", last);
                return CommonResult.failed("WRITE_FAILED：事件号重生成超限/归并互斥未收敛");
            } finally {
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("WRITE_FAILED");
        }
    }

    /** 列清单逐字 = G-41 的列级 INSERT 授权（不含 severity/status/detect_count，全部取 DDL 默认） */
    private long insertIncident(Connection c, String incidentNo, String fingerprint, long orderId,
                                String orderSn, String title) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ops_incident (incident_no, fingerprint,"
                + " type, order_id, order_sn, title, detected_at, source) VALUES (?, ?, ?, ?, ?, ?, NOW(), 2)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, incidentNo);
            ps.setString(2, fingerprint);
            ps.setString(3, MANUAL_REPORT_TYPE);
            ps.setLong(4, orderId);
            ps.setString(5, orderSn);
            ps.setString(6, title);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("报障未取得自增 id");
                }
                return keys.getLong(1);
            }
        }
    }

    /** 报障正文落成一条人工采集的证据（source_type=1 / collected_by=human，⛔ 冒充 detector，⛔ 丢掉 description） */
    private void insertReportEvidence(Connection c, long incidentId, long orderId, String orderSn,
                                      String title, String description) throws SQLException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_sn", orderSn);
        payload.put("title", title);
        payload.put("description", description);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ops_incident_evidence (incident_id,"
                + " source_type, reference_id, payload, observed_at, collected_by)"
                + " VALUES (?, 1, ?, ?, NOW(), 'human')")) {
            ps.setLong(1, incidentId);
            ps.setString(2, MANUAL_OBJECT_TABLE + ":" + orderId);
            ps.setString(3, json(payload));
            ps.executeUpdate();
        }
    }

    /** 建单审计（人工轨；actor 只从 Sa-Token 可信上下文取，⛔ 请求体 —— 同 OpsDiagnosisController 的口径） */
    private void insertReportAudit(Connection c, long incidentId, String incidentNo, String orderSn)
            throws SQLException {
        String actor = "admin:" + StpUtil.getLoginIdAsString();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("incident_no", incidentNo);
        detail.put("order_sn", orderSn);
        detail.put("trigger", "POST /ops/incidents");
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ops_audit_event (incident_id, actor,"
                + " action, before_state, after_state, detail, event_key)"
                + " VALUES (?, ?, 'CREATE', NULL, 'OPEN', ?, ?)")) {
            ps.setLong(1, incidentId);
            ps.setString(2, actor);
            ps.setString(3, json(detail));
            ps.setString(4, "incident:" + incidentId + ":CREATE:" + actor + ":manual-report");
            ps.executeUpdate();
        }
    }

    /** 回读刚落的那条，列与 {@code list} 的 IncidentVo 同形（04 §A2；MO-F4n：行里没有 id） */
    private Map<String, Object> incidentRow(Connection c, String incidentNo) throws SQLException {
        Map<String, Object> row = jdbcOne(c, INCIDENT_SELECT + " FROM ops_incident WHERE incident_no = ?",
                incidentNo);
        if (row == null) {
            throw new SQLException("报障回读失败：" + incidentNo);
        }
        return row;
    }

    private static String json(Map<String, Object> value) throws SQLException {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("JSON 序列化失败：" + e.getMessage(), e);
        }
    }

    /** 事件号 = {@code INC-{yyyyMMdd}-{8 位 Crockford Base32}}（唯一性由 uk_ops_incident_no 兜，撞号在调用侧重生成） */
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

    /**
     * 处理备注（04 §A2 v1.3，卡 M13 第二枚写口）：body 只有 {@code {note}} ⇒ 写一条
     * {@code ops_audit_event(action=NOTE)}，⛔ 动业务表（本口不是 close、不是报障，事件的
     * status/title 一字不动，也不另开证据行）。
     *
     * <p>三处口径跟着 {@code ops_audit_event} 的列注释走：① <b>actor 只从 Sa-Token 会话取</b>
     * （人工轨，请求体自报身份一律忽略）；② {@code event_key} 必填且唯一（v1.13 十轮 P1-5），
     * 文法 {@code {obj}:{id}:{action}:{actor}:{判别项}}，判别项本口取<b>备注文本摘要</b> ——
     * 同一条重放撞 {@code uk_ops_audit_event_key} ⇒ 回读既有行（{@code duplicate=true}，⛔ 重复入账），
     * 换一句话就是新一次可追溯的备注；③ 备注不改状态 ⇒ {@code before_state}/{@code after_state} 留 NULL。
     */
    @Operation(summary = "事件处理备注（写审计 action=NOTE；同一条重放幂等）")
    @RequestMapping(value = "/{incidentNo}/notes", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> note(@PathVariable("incidentNo") String incidentNo,
                                                  @RequestBody(required = false) Map<String, Object> body) {
        String note = trimToNull(body == null ? null : body.get("note"));
        if (note == null) {
            return CommonResult.failed(NOTE_REQUIRED);
        }
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> incident = jdbcOne(c, "SELECT id FROM ops_incident WHERE incident_no = ?",
                    incidentNo);
            if (incident == null) {
                return CommonResult.failed(INCIDENT_NOT_FOUND);
            }
            long incidentId = ((Number) incident.get("id")).longValue();
            String actor = "admin:" + StpUtil.getLoginIdAsString();
            String eventKey = "incident:" + incidentId + ":NOTE:" + actor + ":" + textDigest(note);
            boolean duplicate;
            try {
                insertNoteAudit(c, incidentId, actor, incidentNo, note, eventKey);
                duplicate = false;
            } catch (SQLIntegrityConstraintViolationException dup) {
                String message = dup.getMessage() == null ? "" : dup.getMessage();
                if (!message.contains("uk_ops_audit_event_key")) {
                    throw dup;
                }
                duplicate = true; // 同一条备注重放 ⇒ 审计保持一行，回读既有那条
            }
            Map<String, Object> row = jdbcOne(c, NOTE_SELECT + " FROM ops_audit_event WHERE event_key = ?",
                    eventKey);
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

    /** 备注审计（只增不改表的 INSERT；列与 {@code audit} 面读得到的那七键同形） */
    private void insertNoteAudit(Connection c, long incidentId, String actor, String incidentNo, String note,
                                 String eventKey) throws SQLException {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("incident_no", incidentNo);
        detail.put("note", note);
        detail.put("trigger", "POST /ops/incidents/" + incidentNo + "/notes");
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ops_audit_event (incident_id, actor,"
                + " action, before_state, after_state, detail, event_key)"
                + " VALUES (?, ?, 'NOTE', NULL, NULL, ?, ?)")) {
            ps.setLong(1, incidentId);
            ps.setString(2, actor);
            ps.setString(3, json(detail));
            ps.setString(4, eventKey);
            ps.executeUpdate();
        }
    }

    /** 判别项 = 文本的 SHA-256 前 16 位（确定性 ⇒ 重放同键；⛔ 用随机串，那等于放弃审计幂等） */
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

    /**
     * 关单（04 §A2，卡 M13 第三枚写口）：body 只有 {@code {reason}} ⇒ 目标态固定 6 CLOSED，
     * 合法来源 = {4 RESOLVED, 7 FALSE_POSITIVE}（04 §A2「仅 RESOLVED/FALSE_POSITIVE 可关」；
     * 03 §4.1 的「按目标态各自的合法来源」在本口只剩这一个目标态）。
     *
     * <p>裁决权在<b>原子 CAS</b>：{@code UPDATE … WHERE incident_no = ? AND status IN (4,7)}，
     * 更新数 0 ⇒ 结构化 409。先读那一次只用来区分「404 / 给出当前态 / 审计 before_state」，
     * ⛔ 不拿它当写守卫 —— 读后写窗口里状态被别人改走 ⇒ CAS 0 行 ⇒ 拒绝且不覆盖。
     *
     * <p>列面 = G-42 的 {@code UPDATE(status, resolved_at)} 两列，⛔ 顺手改 title/severity。
     * {@code resolved_at} 走 {@code COALESCE(resolved_at, NOW())}：既有值保留（它是 MTTR 终点，
     * close 不是新的解决时间），只有 FALSE_POSITIVE 这类没填过的才补。审计 actor 只从 Sa-Token 会话取。
     */
    @Operation(summary = "事件关单（仅 RESOLVED/FALSE_POSITIVE ⇒ CLOSED）")
    @RequestMapping(value = "/{incidentNo}/close", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> close(@PathVariable("incidentNo") String incidentNo,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        String reason = trimToNull(body == null ? null : body.get("reason"));
        if (reason == null) {
            return CommonResult.failed(REASON_REQUIRED);
        }
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                Map<String, Object> incident = jdbcOne(c,
                        "SELECT id, status FROM ops_incident WHERE incident_no = ?", incidentNo);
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
                int updated;
                try (PreparedStatement ps = c.prepareStatement("UPDATE ops_incident SET status = "
                        + CLOSED_STATUS + ", resolved_at = COALESCE(resolved_at, NOW())"
                        + " WHERE incident_no = ? AND status IN (" + CLOSE_SOURCE_STATUSES + ")")) {
                    ps.setString(1, incidentNo);
                    updated = ps.executeUpdate();
                }
                if (updated == 0) {
                    c.rollback();
                    return CommonResult.failed(NOT_CLOSABLE,
                            NOT_CLOSABLE.getMessage() + "（并发：读取后事件状态已改变）");
                }
                String actor = "admin:" + StpUtil.getLoginIdAsString();
                String eventKey = "incident:" + incidentId + ":CLOSE:" + actor + ":" + textDigest(reason);
                try {
                    insertCloseAudit(c, incidentId, actor, incidentNo, stateName(current), reason, eventKey);
                } catch (SQLIntegrityConstraintViolationException dup) {
                    String message = dup.getMessage() == null ? "" : dup.getMessage();
                    if (!message.contains("uk_ops_audit_event_key")) {
                        throw dup;
                    }
                    // 同 actor 同理由的关单重放 ⇒ 审计保持一行（事件已在本次事务里收敛到 CLOSED）
                }
                c.commit();
                return CommonResult.success(incidentRow(c, incidentNo));
            } finally {
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("WRITE_FAILED");
        }
    }

    /** 目标态 6 CLOSED 的合法来源（04 §A2）；新增目标态时按各自来源加一行，⛔ 一个 if 罩住所有目标态 */
    private static boolean closableFrom(int status) {
        return status == 4 || status == 7;
    }

    /** 状态码 → 03 §3.1 的状态名（审计 before_state 与拒绝报文用） */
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

    /** 关单审计（只增不改；before/after 记来源态与目标态，理由进 detail） */
    private void insertCloseAudit(Connection c, long incidentId, String actor, String incidentNo,
                                  String beforeState, String reason, String eventKey) throws SQLException {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("incident_no", incidentNo);
        detail.put("reason", reason);
        detail.put("trigger", "POST /ops/incidents/" + incidentNo + "/close");
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ops_audit_event (incident_id, actor,"
                + " action, before_state, after_state, detail, event_key)"
                + " VALUES (?, ?, 'CLOSE', ?, 'CLOSED', ?, ?)")) {
            ps.setLong(1, incidentId);
            ps.setString(2, actor);
            ps.setString(3, beforeState);
            ps.setString(4, json(detail));
            ps.setString(5, eventKey);
            ps.executeUpdate();
        }
    }

    /** 详情：主卡 + 最新一版计划摘要 + 最新一次诊断摘要 */
    @Operation(summary = "异常事件详情（主卡 + 最新计划/诊断摘要）")
    @RequestMapping(value = "/{incidentNo}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> detail(@PathVariable("incidentNo") String incidentNo) {
        try {
            Map<String, Object> incident = jdbcOne("SELECT *, " + DOMAIN_EXPR + " AS domain"
                            + " FROM ops_incident WHERE incident_no = ?",
                    incidentNo);
            if (incident == null) {
                return CommonResult.failed(INCIDENT_NOT_FOUND);
            }
            Long incidentId = ((Number) incident.get("id")).longValue();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("incident", incident);
            data.put("latest_plan", jdbcOne("SELECT id, version, action, risk_level, status,"
                    + " approval_eligible, reason, create_time FROM ops_repair_plan WHERE incident_id = ?"
                    + " ORDER BY id DESC LIMIT 1", incidentId));
            data.put("latest_diagnosis", jdbcOne("SELECT id, status, create_time, finished_at"
                    + " FROM ops_diagnosis_run WHERE incident_id = ? ORDER BY id DESC LIMIT 1", incidentId));
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 证据列表（payload 全量） */
    @Operation(summary = "事件证据列表")
    @RequestMapping(value = "/{incidentNo}/evidence", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> evidence(@PathVariable("incidentNo") String incidentNo) {
        CommonResult<List<Map<String, Object>>> result = scoped(incidentNo,
                "SELECT e.id, e.source_type, e.reference_id, e.payload,"
                        + " e.observed_at, e.collected_by FROM ops_incident_evidence e WHERE e.incident_id = ?"
                        + " ORDER BY e.id ASC");
        // MO-D104-WO-5：kind 由 source_type 派生（03 §3.2 的枚举 1~4），与裸列并列回（前端不必猜）
        if (result.getData() != null) {
            for (Map<String, Object> row : result.getData()) {
                row.put("kind", kindOf(row.get("source_type")));
            }
        }
        return result;
    }

    /** source_type（1 DB_SNAPSHOT / 2 EXTERNAL_API / 3 RAG / 4 AUDIT）→ 04 v1.20 的稳定 kind；未登记 ⇒ null */
    static String kindOf(Object sourceType) {
        if (!(sourceType instanceof Number)) {
            return null;
        }
        switch (((Number) sourceType).intValue()) {
            case 1:
                return "db_snapshot";
            case 2:
                return "external_api";
            case 3:
                return "rag";
            case 4:
                return "audit";
            default:
                return null;
        }
    }

    /** 诊断运行列表 */
    @Operation(summary = "事件诊断运行列表")
    @RequestMapping(value = "/{incidentNo}/diagnoses", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> diagnoses(@PathVariable("incidentNo") String incidentNo) {
        return scoped(incidentNo, "SELECT r.id, r.status, r.create_time, r.finished_at,"
                + " r.model_version FROM ops_diagnosis_run r WHERE r.incident_id = ? ORDER BY r.id ASC");
    }

    /** 审计轨迹（只增不改的 ops_audit_event 流） */
    @Operation(summary = "事件审计轨迹")
    @RequestMapping(value = "/{incidentNo}/audit", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> audit(@PathVariable("incidentNo") String incidentNo) {
        return scoped(incidentNo, "SELECT a.id, a.actor, a.action, a.before_state, a.after_state,"
                + " a.detail, a.create_time FROM ops_audit_event a WHERE a.incident_id = ?"
                + " ORDER BY a.id ASC");
    }

    private CommonResult<List<Map<String, Object>>> scoped(String incidentNo, String sql) {
        try {
            Map<String, Object> incident = jdbcOne("SELECT id FROM ops_incident WHERE incident_no = ?",
                    incidentNo);
            if (incident == null) {
                return CommonResult.failed(INCIDENT_NOT_FOUND);
            }
            return CommonResult.success(jdbcQuery(sql, ((Number) incident.get("id")).longValue()));
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** ops_* 表的裸 JDBC 查询（列名→小写键的 Map 行）；自开连接，供只读 GET 面用 */
    private List<Map<String, Object>> jdbcQuery(String sql, List<Object> args) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return jdbcQuery(c, sql, args);
        }
    }

    /** 同一条查询跑在调用方给的那枚连接上（写口要用它 ⇒ 与 INSERT 同事务、且看得见刚提交的行） */
    private static List<Map<String, Object>> jdbcQuery(Connection c, String sql, List<Object> args)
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

    private List<Map<String, Object>> jdbcQuery(String sql, Object... args) throws SQLException {
        List<Object> list = new ArrayList<>();
        for (Object a : args) {
            list.add(a);
        }
        return jdbcQuery(sql, list);
    }

    private Map<String, Object> jdbcOne(String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Map<String, Object> jdbcOne(Connection c, String sql, Object... args) throws SQLException {
        List<Object> list = new ArrayList<>();
        for (Object a : args) {
            list.add(a);
        }
        List<Map<String, Object>> rows = jdbcQuery(c, sql, list);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Long jdbcScalar(String sql, List<Object> args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(sql, args);
        if (rows.isEmpty()) {
            return 0L;
        }
        Object value = rows.get(0).values().iterator().next();
        return value == null ? 0L : ((Number) value).longValue();
    }

    private static void bind(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            ps.setObject(i + 1, args.get(i));
        }
    }
}
