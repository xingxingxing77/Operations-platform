package com.dev.mall.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.OpsPermissionChecker;
import com.dev.mall.service.UmsAdminService;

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
 * 异常事件接口：列表、详情、证据、诊断、审计五个只读入口，加上人工报障、处理备注、关单三个写入入口
 * （{@code POST /ops/incidents}、{@code POST /ops/incidents/{no}/notes}、{@code POST /ops/incidents/{no}/close}）。
 *
 * <p>ops_* 表没有 MyBatis 代码生成映射，因此直接使用 JDBC：所有值都走占位符，拼进 SQL 的只有固定片段，
 * 不接受调用方传入的 SQL 文本。
 *
 * <p>写入语句的列清单必须与 mall-admin 所用数据库账号的列级授权一致，多一列会被数据库以 1143 拒绝；
 * {@code status}、{@code severity}、{@code detect_count} 不在授权列内，前两者取建表默认值。
 *
 * <p>错误语义：入参校验失败返回 400，事件不存在返回 404，状态不允许关单返回 409；数据库异常不向外暴露细节，
 * 读接口统一返回 READ_FAILED，写接口统一返回 WRITE_FAILED，具体原因只写服务端日志。
 *
 * <p>整个控制器受配置开关 {@code mall.ops.enabled} 控制：开关关闭时不注册任何路由，请求返回 404。
 */
@Controller
@Hidden
@Tag(name = "OpsIncidentController", description = "MallOps 异常事件接口")
@RequestMapping("/ops/incidents")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsIncidentController {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpsIncidentController.class);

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

    /**
     * 人工报障的归并指纹占位：文法沿用检测器 {@code mall-ai/app/ops_rules.py#fingerprint}
     * 的 {@code {规则}:{对象主键}:{对象表名}}，只是规则位取固定串 {@code MANUAL}。
     * 这里不自造算法：检测器那套是唯一的指纹来源，人工报障只是把事件放进同一个归并位置。
     */
    private static final String MANUAL_RULE_SLOT = "MANUAL";
    private static final String MANUAL_OBJECT_TABLE = "oms_order";
    /** 人工报障的事件类型：type 列非空，检测器那一侧的类型来自规则表，人工报障没有规则，因此固定为这一档。 */
    private static final String MANUAL_REPORT_TYPE = "MANUAL_REPORT";
    /** 活动状态集合：1 OPEN、2 IN_PROGRESS、3 WAITING_REPAIR、5 ESCALATED，与表上生成列 fingerprint_active 的判定一致。 */
    private static final String ACTIVE_SET = "(1, 2, 3, 5)";
    /**
     * 业务域（A~E）在读取时从指纹派生，不新增列，也不维护第二份 type→domain 映射：
     * 指纹文法为 {@code {规则id}:{对象主键}:{对象表名}}，规则 id 的首字母（A1、B3 等）就是业务域；
     * 人工报障的规则位固定为 MANUAL，归入订单域 A。不要在库里新增 domain 列，否则会出现两份事实来源。
     */
    private static final String DOMAIN_EXPR = "CASE WHEN fingerprint LIKE 'MANUAL:%' THEN 'A'"
            + " WHEN LEFT(fingerprint, 1) IN ('A', 'B', 'C', 'D', 'E') THEN LEFT(fingerprint, 1)"
            + " ELSE 'UNKNOWN' END";

    /** 写入接口回读用的列，与列表接口返回的九个字段一致；不把表的全部列直接返回给前端。 */
    private static final String INCIDENT_SELECT = "SELECT incident_no, type, severity, status, title, order_sn,"
            + " detected_at, last_seen_at, detect_count, " + DOMAIN_EXPR + " AS domain";

    /** 备注接口回读用的列，与审计接口返回的七个字段一致。 */
    private static final String NOTE_SELECT = "SELECT id, actor, action, before_state, after_state, detail,"
            + " create_time";
    /** event_key 中文本摘要取多少位十六进制字符：event_key 列上限 128，需给前缀留出余量。 */
    private static final int AUDIT_DIGEST_CHARS = 16;

    /**
     * 关单的合法来源状态：4 RESOLVED、7 FALSE_POSITIVE，目标状态固定为 6 CLOSED。
     * 请求体只带 reason，无法指定目标状态，所以这里只有这一个目标状态；
     * 将来新增目标状态时按各自的来源单独判断，不要用一个 if 覆盖所有目标状态。
     */
    private static final String CLOSE_SOURCE_STATUSES = "4, 7";
    private static final int CLOSED_STATUS = 6;
    /** 活动状态集合见 {@link #ACTIVE_SET}；关单只是终态之间的人工收敛（4/7 ⇒ 6），不影响表上用于归并的生成列。 */

    /** 事件号文法 {@code INC-{yyyyMMdd}-{8 位 Crockford Base32}}，与检测器生成事件号的形式一致。 */
    private static final String CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private DataSource dataSource;
    @Autowired
    private UmsAdminService umsAdminService;

    /** 事件列表：按状态、严重度、类型、业务域、关键字筛选并分页；pageSize 上限 100 由全局参数校验统一拦截。 */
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
            // 域筛选复用字段的同一条派生表达式；domain 参数区分大小写，调用方需传大写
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
     * 人工报障：请求体三键 {@code {order_sn, title, description}}，写入一条 source=2 的事件。
     *
     * <p>是否归并到既有事件由数据库判断，本接口不自行计算：按检测器文法填一枚
     * {@code MANUAL:{订单主键}:oms_order} 指纹，同一指纹仍在活动状态集合里时，插入会撞唯一键
     * {@code uk_ops_incident_fp_active}（错误码 1062），于是回读既有事件并返回 created=false，
     * 不再新建第二行；若那条事件已进入终态，表上用于归并的生成列已为 NULL，插入自然成功，得到新事件。
     * 归并分支只读不写：mall-admin 使用的数据库账号 ops_writer_admin 只能更新 status 与 resolved_at，
     * last_seen_at、detect_count 的补记权限属于检测器账号，所以这里不会改动那两列。
     *
     * <p>事件行、一条证据（collected_by=human，承载 description）和一条 CREATE 审计在同一事务内写入；
     * 审计的操作人只从登录会话取，不采信请求体里的自报身份。
     */
    @Operation(summary = "人工报障（source=2；同指纹活动态归并回既有事件）")
    @RequestMapping(value = "", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> report(@RequestBody(required = false) Map<String, Object> body) {
        // 🔴 MO-Fix-K：补上与 repair-plan 家族同族的资源位校验 —— 这个写口改前仅登录即可调，
        //    任何拿到后台登录态的账号都能触发。失败关闭，措辞单点走 AiOperationsPermission 字典。
        UserDto opsUser = umsAdminService.getCurrentUserDto();
        if (opsUser == null) {
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!OpsPermissionChecker.granted(opsUser, OpsPermissionChecker.Kind.EXECUTE)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, OpsPermissionChecker.denyMessage());
        }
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
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 事件面，详见服务端日志）", e);
            return CommonResult.failed("WRITE_FAILED");
        }
    }

    /** 插入列清单与数据库账号的列级 INSERT 授权一致：不含 severity、status、detect_count，它们取建表默认值。 */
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

    /** 把报障正文写成一条人工采集的证据（source_type=1、collected_by=human），不伪装成检测器采集，也不丢弃 description。 */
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

    /** 建单审计：操作人只从登录会话的可信上下文取，不用请求体，与诊断接口的处理方式一致。 */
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

    /** 回读刚写入的那条事件，字段与列表接口返回的结构一致；行内不含 id。 */
    private Map<String, Object> incidentRow(Connection c, String incidentNo) throws SQLException {
        Map<String, Object> row = jdbcOne(c, INCIDENT_SELECT + " FROM ops_incident WHERE incident_no = ?",
                incidentNo);
        if (row == null) {
            throw new SQLException("报障回读失败：" + incidentNo);
        }
        return row;
    }

    /** 把 Map 序列化成 JSON 文本；序列化失败转成 SQLException，由外层统一按写入失败处理。 */
    private static String json(Map<String, Object> value) throws SQLException {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("JSON 序列化失败：" + e.getMessage(), e);
        }
    }

    /**
     * 生成事件号 {@code INC-{yyyyMMdd}-{8 位 Crockford Base32}}；
     * 唯一性由唯一键 uk_ops_incident_no 兜底，撞号由调用方重试。
     */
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
     * 处理备注：请求体只有 {@code {note}}，写入一条 action=NOTE 的审计记录，不改动业务表
     * （本接口既不是关单也不是报障，事件的 status、title 不变，也不新增证据行）。
     *
     * <p>三条约束来自审计表的列定义：① 操作人只从登录会话取，请求体里的自报身份一律忽略；
     * ② event_key 必填且唯一，文法为 {@code {对象}:{id}:{动作}:{操作人}:{判别项}}，这里的判别项是备注文本的摘要，
     * 同一条备注重放会撞唯一键 uk_ops_audit_event_key，此时回读既有行并返回 duplicate=true，不重复记录；
     * 换一句话就是一次新的、可追溯的备注；③ 备注不改变状态，before_state 与 after_state 留空。
     */
    @Operation(summary = "事件处理备注（写审计 action=NOTE；同一条重放幂等）")
    @RequestMapping(value = "/{incidentNo}/notes", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> note(@PathVariable("incidentNo") String incidentNo,
                                                  @RequestBody(required = false) Map<String, Object> body) {
        // 🔴 MO-Fix-K：补上与 repair-plan 家族同族的资源位校验 —— 这个写口改前仅登录即可调，
        //    任何拿到后台登录态的账号都能触发。失败关闭，措辞单点走 AiOperationsPermission 字典。
        UserDto opsUser = umsAdminService.getCurrentUserDto();
        if (opsUser == null) {
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!OpsPermissionChecker.granted(opsUser, OpsPermissionChecker.Kind.EXECUTE)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, OpsPermissionChecker.denyMessage());
        }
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
                duplicate = true; // 同一条备注重放，审计只保留一行，回读既有那条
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

    /** 写入备注审计：只做 INSERT，不更新任何表；列与审计接口返回的七个字段一致。 */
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

    /** 判别项取文本 SHA-256 的前 16 位十六进制字符；确定性保证重放得到同一个 event_key，不要改用随机串，否则审计失去幂等性。 */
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
     * 关单：请求体只有 {@code {reason}}，目标状态固定为 6 CLOSED，合法来源只有 4 RESOLVED 与 7 FALSE_POSITIVE。
     *
     * <p>并发判定依赖一条原子的条件更新：{@code UPDATE … WHERE incident_no = ? AND status IN (4,7)}，
     * 影响行数为 0 就返回 409。之前的查询只用来区分 404、给出当前状态、记录审计的 before_state，
     * 不用它当写入前的判断：读与写之间状态若被他人改走，条件更新影响 0 行，请求被拒绝且不会覆盖别人的修改。
     *
     * <p>只更新 status 与 resolved_at 两列，不顺手改 title 或 severity。
     * resolved_at 用 {@code COALESCE(resolved_at, NOW())}：已有值保留，因为它是平均修复时长的终点，
     * 关单不是新的解决时间；只有 FALSE_POSITIVE 这类从未填过的才补上。审计操作人只从登录会话取。
     */
    @Operation(summary = "事件关单（仅 RESOLVED/FALSE_POSITIVE ⇒ CLOSED）")
    @RequestMapping(value = "/{incidentNo}/close", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> close(@PathVariable("incidentNo") String incidentNo,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        // 🔴 MO-Fix-K：补上与 repair-plan 家族同族的资源位校验 —— 这个写口改前仅登录即可调，
        //    任何拿到后台登录态的账号都能触发。失败关闭，措辞单点走 AiOperationsPermission 字典。
        UserDto opsUser = umsAdminService.getCurrentUserDto();
        if (opsUser == null) {
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!OpsPermissionChecker.granted(opsUser, OpsPermissionChecker.Kind.EXECUTE)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, OpsPermissionChecker.denyMessage());
        }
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
                    // 同一操作人、同一理由的关单重放，审计只保留一行（事件已在本事务内收敛到 CLOSED）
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

    /** 目标状态 6 CLOSED 的合法来源；将来新增目标状态时按各自的来源单独判断，不要用一个 if 覆盖所有目标状态。 */
    private static boolean closableFrom(int status) {
        return status == 4 || status == 7;
    }

    /** 状态码转状态名，用于审计的 before_state 和拒绝提示。 */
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

    /** 写入关单审计：只增不改，before/after 记录来源状态与目标状态，理由写入 detail。 */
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

    /** 事件详情：事件本身，加上最新一版修复计划和最新一次诊断的摘要。 */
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

    /** 证据列表，payload 全量返回。 */
    @Operation(summary = "事件证据列表")
    @RequestMapping(value = "/{incidentNo}/evidence", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> evidence(@PathVariable("incidentNo") String incidentNo) {
        CommonResult<List<Map<String, Object>>> result = scoped(incidentNo,
                "SELECT e.id, e.source_type, e.reference_id, e.payload,"
                        + " e.observed_at, e.collected_by FROM ops_incident_evidence e WHERE e.incident_id = ?"
                        + " ORDER BY e.id ASC");
        // kind 由 source_type 派生（枚举 1~4），与原始列一起返回，前端不必自己映射
        if (result.getData() != null) {
            for (Map<String, Object> row : result.getData()) {
                row.put("kind", kindOf(row.get("source_type")));
            }
        }
        return result;
    }

    /** 把 source_type（1 DB_SNAPSHOT / 2 EXTERNAL_API / 3 RAG / 4 AUDIT）转成稳定的 kind 名称；未登记的值返回 null。 */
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

    /** 诊断运行列表。 */
    @Operation(summary = "事件诊断运行列表")
    @RequestMapping(value = "/{incidentNo}/diagnoses", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> diagnoses(@PathVariable("incidentNo") String incidentNo) {
        return scoped(incidentNo, "SELECT r.id, r.status, r.create_time, r.finished_at,"
                + " r.model_version FROM ops_diagnosis_run r WHERE r.incident_id = ? ORDER BY r.id ASC");
    }

    /** 审计轨迹（只增不改的 ops_audit_event 记录流）。 */
    @Operation(summary = "事件审计轨迹")
    @RequestMapping(value = "/{incidentNo}/audit", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> audit(@PathVariable("incidentNo") String incidentNo) {
        return scoped(incidentNo, "SELECT a.id, a.actor, a.action, a.before_state, a.after_state,"
                + " a.detail, a.create_time FROM ops_audit_event a WHERE a.incident_id = ?"
                + " ORDER BY a.id ASC");
    }

    /** 公共的按事件读取：先按事件号解析事件 id，不存在时返回 404，存在则用该 id 执行给定查询。 */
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

    /** ops_* 表的直接 JDBC 查询，返回以列名小写为键的行；自己开连接，供只读接口使用。 */
    private List<Map<String, Object>> jdbcQuery(String sql, List<Object> args) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return jdbcQuery(c, sql, args);
        }
    }

    /** 在调用方给的连接上执行查询：写入接口用它，保证与 INSERT 处于同一事务并能读到本事务刚写入的行。 */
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

    /** 可变参数版本，转成列表后走统一实现。 */
    private List<Map<String, Object>> jdbcQuery(String sql, Object... args) throws SQLException {
        List<Object> list = new ArrayList<>();
        for (Object a : args) {
            list.add(a);
        }
        return jdbcQuery(sql, list);
    }

    /** 单行查询，没有结果时返回 null。 */
    private Map<String, Object> jdbcOne(String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 在给定连接上做单行查询，没有结果时返回 null。 */
    private static Map<String, Object> jdbcOne(Connection c, String sql, Object... args) throws SQLException {
        List<Object> list = new ArrayList<>();
        for (Object a : args) {
            list.add(a);
        }
        List<Map<String, Object>> rows = jdbcQuery(c, sql, list);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 取第一行第一列作为计数；空结果或空值按 0 处理。 */
    private Long jdbcScalar(String sql, List<Object> args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(sql, args);
        if (rows.isEmpty()) {
            return 0L;
        }
        Object value = rows.get(0).values().iterator().next();
        return value == null ? 0L : ((Number) value).longValue();
    }

    /** 按参数顺序绑定占位符。 */
    private static void bind(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            ps.setObject(i + 1, args.get(i));
        }
    }
}
