package com.dev.mall.controller;

import cn.hutool.json.JSON;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.AiOperationsPermission;
import com.dev.mall.component.OpsRepairGateway;
import com.dev.mall.ops.ActionRegistry;
import com.dev.mall.service.UmsAdminService;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.sql.DataSource;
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
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * MallOps 修复计划与审批的 A4 端点群（04 §A4；卡 M7）。
 *
 * <p>11 个口：repair-plans 列表/详情/precheck/approval-challenge/approve/reject/execute、executions 列表/详情、
 * audit-logs、policy。整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}：门控关闭 ⇒ 路由不注册（404 语义）。
 *
 * <p>🔴 实现落法（与 04 §A4 / 卡 M7 逐条对齐）：
 * <ul>
 *   <li><b>身份只从 Sa-Token 取</b>：{@code approver}/{@code actor} 一律取
 *       {@link UserDto#getUsername()}（经 {@link UmsAdminService#getCurrentUserDto()}）；请求体自报身份字段**一律忽略**；
 *       {@code confirmed:true} 这类客户端布尔**不作任何通过条件**（卡 v1.16 ⑳㉑）。</li>
 *   <li><b>审批二次确认由服务端签发挑战</b>：{@code GET /approval-challenge} 绑「Sa-Token 主体 + plan_id + version +
 *       命令摘要 + TTL」写 Redis（⛔ 不存 ops 表）；{@code approve} 用 **GETDEL（Lua 原子）**消费，
 *       ⛔ 不用「先查后删」两步（并发两请求都批准就是那个洞）。</li>
 *   <li><b>计划状态只走两枚过程</b>：批准 = {@code CALL ops_approve_plan}；precheck 推进 = {@code CALL ops_plan_transition}；
 *       本类**对 plan/execution 无任何直写 SQL**（{@code ops_writer_admin} 对 plan 无 UPDATE，想写也写不动）。
 *       唯一一处直写是 {@code persistApprovalComment}：批准成功后把审批说明落一条 {@code action=NOTE} 的审计行
 *       （R2/B-17；审计表本就走 INSERT 授权 G-49，且只增不改）。</li>
 *   <li><b>执行编排在 {@link OpsRepairGateway}</b>：{@code execute} 只做权限门 + If-Match/Idempotency-Key 解出 + 委托。</li>
 *   <li><b>{@code /ops/policy} 的 {@code actions} 只从 {@link ActionRegistry#list()} 取</b>：⛔ 不在本类养第二份动作清单。</li>
 * </ul>
 *
 * <p>🟠 三处口径（回执报告）：① 权限门挂在**写口 + approval-challenge**（读口 list/detail/executions/audit-logs/policy
 * 不过权限门，与 {@code OpsIncidentController} 只读面同一形制）；② 挑战令牌键名 {@code mall:ops:approval-challenge:}，
 * 值 {@code subject|plan_id|version|digest|expiresAt}；③ {@code execute} 的 {@code If-Match} 按 04 契约**必带**，
 * 缺 ⇒ 409（版本未绑定的旧审批不可用，⛔ 不回落成"读当前版本就当匹配"）。
 */
@Controller
@Hidden
@Tag(name = "OpsRepairPlanController", description = "MallOps 修复计划与审批（A4）")
@RequestMapping("/ops")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsRepairPlanController {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpsRepairPlanController.class);

    private static final IErrorCode PLAN_NOT_FOUND = new IErrorCode() {
        @Override
        public long getCode() {
            return 404;
        }

        @Override
        public String getMessage() {
            return "OPS_PLAN_NOT_FOUND";
        }
    };

    private static final IErrorCode EXECUTION_NOT_FOUND = new IErrorCode() {
        @Override
        public long getCode() {
            return 404;
        }

        @Override
        public String getMessage() {
            return "OPS_EXECUTION_NOT_FOUND";
        }
    };

    /** 审批挑战令牌 Redis 键前缀（⛔ 不与 ops 表混存 —— 同库可读即可伪造）。 */
    static final String CHALLENGE_KEY_PREFIX = "mall:ops:approval-challenge:";

    /** 原子消费（GET + DEL 一趟 Lua）：⛔ 拆成"先查后删"两步 = 并发两请求都批准（卡 v1.16 ⑳）。 */
    private static final String GETDEL_LUA =
            "local v = redis.call('GET', KEYS[1]); if v then redis.call('DEL', KEYS[1]) end; return v;";
    private static final DefaultRedisScript<String> GETDEL =
            new DefaultRedisScript<>(GETDEL_LUA, String.class);

    @Autowired
    private DataSource dataSource;
    @Autowired
    private UmsAdminService umsAdminService;
    @Autowired
    private OpsRepairGateway gateway;
    @Autowired
    private ActionRegistry actionRegistry;
    @Autowired
    private StringRedisTemplate redis;

    @Value("${mall.ops.repair.max-auto-level:1}")
    private int maxAutoLevel;
    @Value("${mall.ops.repair.stale-minutes:30}")
    private int staleMinutes;
    @Value("${mall.ops.detect.grace-minutes:30}")
    private int graceMinutes;
    @Value("${mall.ops.repair.approval-challenge-ttl-seconds:300}")
    private long challengeTtlSeconds;

    // ------------------------------------------------------------------
    // 读口
    // ------------------------------------------------------------------

    @Operation(summary = "修复计划列表（筛选 + 分页）")
    @RequestMapping(value = "/repair-plans", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<Map<String, Object>>> listRepairPlans(
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "incidentNo", required = false) String incidentNo,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "20") Integer pageSize) {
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
        try {
            Long total = jdbcScalar("SELECT COUNT(*) FROM ops_repair_plan p"
                    + " JOIN ops_incident i ON i.id = p.incident_id" + where, args);
            List<Object> pageArgs = new ArrayList<>(args);
            pageArgs.add(pageSize);
            pageArgs.add((pageNum - 1) * pageSize);
            // 🔴 MO-WRAP-R6④②（2026-10-20）：补 `p.created_by` —— 真源表**一直有**这列
            //    （upgrade-ops-tables.sql:120 `created_by VARCHAR(32) NOT NULL DEFAULT 'agent'`），
            //    投影 `PlanSummary` 也声明了它（ops-api.yaml:253），唯独这条列表 SELECT 没取
            //    ⇒ 前端只能把发起人念成"后端未回传"（src/apis/ops.ts:520-524 的 MO-F4n 真机证）。
            //    判据 = OpsRepairPlanListFieldParityTest 三格（投影闭环 / 本字段必取 / 白名单自净）。
            //    ⛔ 别顺手写成 `created_at`：表列真名是 `create_time`（ops 全族一致），
            //    投影那枚 `created_at` 由前端归一层映射，改这里对齐不了任何东西。
            List<Map<String, Object>> rows = jdbcQuery(
                    "SELECT p.id, p.incident_id, i.incident_no, p.version, p.action, p.risk_level, p.status,"
                            + " p.approval_eligible, p.reason, p.approved_by, p.created_by,"
                            + " p.create_time, p.update_time"
                            + " FROM ops_repair_plan p JOIN ops_incident i ON i.id = p.incident_id" + where
                            + " ORDER BY p.id DESC LIMIT ? OFFSET ?", pageArgs);
            return CommonResult.success(page(pageNum, pageSize, total, rows));
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 修复计划面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    @Operation(summary = "修复计划详情（前置条件逐条 + 参数 + 状态机轨迹）")
    @RequestMapping(value = "/repair-plans/{planId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> repairPlanDetail(@PathVariable("planId") long planId) {
        try {
            Map<String, Object> plan = readPlanRow(planId);
            if (plan == null) {
                return CommonResult.failed(PLAN_NOT_FOUND);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("plan", plan);
            data.put("preconditions", parseJsonList(plan.get("preconditions")));
            data.put("params", parseJson(plan.get("params")));
            data.put("risk_level", plan.get("risk_level"));
            data.put("version", plan.get("version"));
            // 🔴 R1（F-02）：把该动作「要不要人工审批」投影给页面 —— 免审批的 L1 动作停在
            //    PRECHECKED(2) 等执行（03 §4.1 的 2→5 边），页面少了这一格就只认 APPROVED(4)
            //    ⇒ 那条免审批边在后台界面永远点不到（只能走 curl）。未注册 ⇒ `approvalRequired`
            //    失败关闭返回 true（页面按需审批处理，⛔ 猜成免审批）。
            data.put("approval_required", actionRegistry.approvalRequired(str(plan.get("action"))));
            data.put("status_history", jdbcQuery(
                    "SELECT a.actor, a.action, a.before_state, a.after_state, a.detail, a.event_key, a.create_time"
                            + " FROM ops_audit_event a"
                            + " WHERE JSON_UNQUOTE(JSON_EXTRACT(a.detail, '$.plan_id')) = ? OR a.event_key LIKE ?"
                            + " ORDER BY a.id ASC",
                    String.valueOf(planId), "plan:" + planId + ":%"));
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 修复计划面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    @Operation(summary = "执行记录列表（筛选 + 分页）")
    @RequestMapping(value = "/executions", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<Map<String, Object>>> listExecutions(
            @RequestParam(value = "planId", required = false) Long planId,
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "20") Integer pageSize) {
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
        try {
            Long total = jdbcScalar("SELECT COUNT(*) FROM ops_repair_execution e" + where, args);
            List<Object> pageArgs = new ArrayList<>(args);
            pageArgs.add(pageSize);
            pageArgs.add((pageNum - 1) * pageSize);
            List<Map<String, Object>> rows = jdbcQuery(
                    "SELECT e.id, e.plan_id, e.plan_version, e.order_id, e.action, e.status, e.outcome_code,"
                            + " e.fence, e.finished_at, e.create_time FROM ops_repair_execution e" + where
                            + " ORDER BY e.id DESC LIMIT ? OFFSET ?", pageArgs);
            return CommonResult.success(page(pageNum, pageSize, total, rows));
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 修复计划面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    @Operation(summary = "执行记录详情（precheck 逐条读数 + before/after + verify_result）")
    @RequestMapping(value = "/executions/{executionId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> executionDetail(@PathVariable("executionId") long executionId) {
        try {
            Map<String, Object> row = jdbcOne("SELECT * FROM ops_repair_execution WHERE id = ?", executionId);
            if (row == null) {
                return CommonResult.failed(EXECUTION_NOT_FOUND);
            }
            Map<String, Object> data = new LinkedHashMap<>(row);
            data.put("precheck_result_parsed", parseJson(row.get("precheck_result")));
            data.put("verify_result_parsed", normalizeVerifyResult(parseJson(row.get("verify_result"))));
            data.put("before_state_parsed", parseJson(row.get("before_state")));
            data.put("after_state_parsed", parseJson(row.get("after_state")));
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 修复计划面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    @Operation(summary = "审计轨迹（筛选 + 分页）")
    @RequestMapping(value = "/audit-logs", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<Map<String, Object>>> auditLogs(
            @RequestParam(value = "actor", required = false) String actor,
            @RequestParam(value = "action", required = false) String action,
            @RequestParam(value = "dateFrom", required = false) String dateFrom,
            @RequestParam(value = "dateTo", required = false) String dateTo,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "20") Integer pageSize) {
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
        try {
            Long total = jdbcScalar("SELECT COUNT(*) FROM ops_audit_event a" + where, args);
            List<Object> pageArgs = new ArrayList<>(args);
            pageArgs.add(pageSize);
            pageArgs.add((pageNum - 1) * pageSize);
            List<Map<String, Object>> rows = jdbcQuery(
                    "SELECT a.id, a.incident_id, a.actor, a.action, a.before_state, a.after_state, a.detail,"
                            + " a.request_id, a.create_time FROM ops_audit_event a" + where
                            + " ORDER BY a.id DESC LIMIT ? OFFSET ?", pageArgs);
            return CommonResult.success(page(pageNum, pageSize, total, rows));
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 修复计划面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    @Operation(summary = "MallOps 策略回显（L0-L3 档位 + 阈值 + 动作注册表）")
    @RequestMapping(value = "/policy", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> policy() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("levels", levels());
        data.put("max_auto_level", maxAutoLevel);
        data.put("stale_minutes", staleMinutes);
        data.put("grace_minutes", graceMinutes);
        // 🔴 actions 只从注册表取（`document/ops/actions.yaml` 唯一真源）——⛔ 不在代码里养第二份清单（04 §A6）
        data.put("actions", actionRegistry.list());
        return CommonResult.success(data);
    }

    // ------------------------------------------------------------------
    // 写口（全部先过权限门）
    // ------------------------------------------------------------------

    @Operation(summary = "执行前预检：服务端重读权威状态逐条核验并签发 precheck 令牌")
    @RequestMapping(value = "/repair-plans/{planId}/precheck", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> precheck(@PathVariable("planId") long planId,
                                                      @RequestHeader(value = "X-Request-Id", required = false) String requestId) {
        UserDto user = currentUser();
        if (user == null) {
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!AiOperationsPermission.granted(user)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, AiOperationsPermission.denyMessage());
        }
        final String actor = user.getUsername();
        try {
            Map<String, Object> plan = readPlanRow(planId);
            if (plan == null) {
                return CommonResult.failed(PLAN_NOT_FOUND);
            }
            int status = number(plan.get("status"));
            int version = number(plan.get("version"));

            List<Map<String, Object>> checks = new ArrayList<>();
            List<String> blocking = new ArrayList<>();

            // 权威重读 0：动作已注册且已启用（注册 ≠ 允许执行；09 §3 边界 4 / 卡 M10 判据「禁用档不可执行」）。
            // fail-closed：查不到 or enabled=false ⇒ 进 blocking，⛔ 不签发预检令牌（execute 无令牌 ⇒ 到不了执行）
            String action = str(plan.get("action"));
            Map<String, Object> registeredAction = findRegisteredAction(action);
            boolean actionOk = registeredAction != null && Boolean.TRUE.equals(registeredAction.get("enabled"));
            checks.add(check("action_registered_and_enabled", actionOk, actionDetail(action, registeredAction)));
            if (!actionOk) {
                blocking.add(registeredAction == null
                        ? "动作未注册（不在 document/ops/actions.yaml）：" + action
                        : "动作未启用（enabled=false，status=" + str(registeredAction.get("status")) + "）：" + action);
            }

            // 权威重读 1：计划状态可预检（1 起草 / 2 已预检 / 3 待审 / 4 已批 ⇒ 都可发令牌；≥5 已进入执行/终态）
            boolean statusOk = status >= 1 && status <= 4;
            checks.add(check("plan_status_precheckable", statusOk, "status_name=" + statusName(status)));
            if (!statusOk) {
                blocking.add("计划当前状态不接受预检：" + statusName(status));
            }

            // 权威重读 2：incident 仍在进行（IN_PROGRESS / WAITING_REPAIR）
            int incidentStatus = number(plan.get("incident_status"));
            boolean incidentOk = incidentStatus == 2 || incidentStatus == 3;
            checks.add(check("incident_active", incidentOk, "incident_status=" + incidentStatus));
            if (!incidentOk) {
                blocking.add("incident 不在进行态（status=" + incidentStatus + "）");
            }

            // 权威重读 3：命令摘要可重算（唯一事实源 = SQL 函数）
            String digest = gateway.commandDigest(planId, str(plan.get("action")));
            boolean digestOk = digest != null && !digest.isEmpty();
            checks.add(check("command_digest_computable", digestOk,
                    digestOk ? "digest_prefix=" + digest.substring(0, Math.min(8, digest.length())) : "不可重算"));
            if (!digestOk) {
                blocking.add("命令摘要重算失败（规则形状不符）");
            }

            // 权威重读 4：计划时前置条件快照逐条回显（**真正的逐条权威重验在 execute 由 portal/网关完成**）
            List<Object> declared = parseJsonList(plan.get("preconditions"));
            for (Object entry : declared) {
                String name = entryName(entry);
                checks.add(check("precondition_snapshot:" + name, true,
                        "计划时快照已声明；权威逐条重验在执行时进行"));
            }

            boolean passed = blocking.isEmpty();
            if (!passed) {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("precheck_id", null);
                data.put("passed", false);
                data.put("checks", checks);
                data.put("blocking_reasons", blocking);
                return CommonResult.success(data);
            }

            // 预检通过 ⇒ 按状态机推进（1→2；**免审批档（L1）到此为止**，3/4 不动）
            // 🔴 卡 M10 启用段（03 §4.1 新增边）：`approval_required=false` 的动作 ⛔ 不进 AWAITING_APPROVAL
            //    —— 它走 PRECHECKED(2) →（执行时）EXECUTING(5)，由数据库侧「2→5 且 risk_level=1」那条边放行。
            if (status == 1) {
                Map<String, Object> t1 = callProc("{CALL ops_plan_transition(?,?,?,?,?)}",
                        planId, 1, 2, actor, "预检通过：计划进入 PRECHECKED");
                if (!"TRANSITIONED".equals(str(t1 == null ? null : t1.get("result_code")))) {
                    return conflict("OPS_PLAN_TRANSITION_FAILED", "1→2 迁移未成功：" + describe(t1));
                }
                status = 2;
                version = number(plan.get("version"));
            }
            if (status == 2 && actionRegistry.approvalRequired(action)) {
                Map<String, Object> t2 = callProc("{CALL ops_plan_transition(?,?,?,?,?)}",
                        planId, 2, 3, actor, "预检通过：提交审批（发资格位）");
                if (!"TRANSITIONED".equals(str(t2 == null ? null : t2.get("result_code")))) {
                    return conflict("OPS_PLAN_TRANSITION_FAILED", "2→3 迁移未成功：" + describe(t2));
                }
                status = 3;
            }

            String precheckId = gateway.signPrecheck(planId, version, System.currentTimeMillis());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("precheck_id", precheckId);
            data.put("passed", true);
            data.put("checks", checks);
            data.put("blocking_reasons", new ArrayList<>());
            data.put("status_name", statusName(status));
            data.put("version", version);
            LOGGER.info("precheck 通过（plan_id={}，actor={}，version={}，request_id={}）", planId, actor, version, requestId);
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("PRECHECK_FAILED（详见服务端日志）", e);
            return CommonResult.failed("PRECHECK_FAILED");
        }
    }

    @Operation(summary = "审批挑战签发（服务端绑主体 + 计划 + 摘要的一次性令牌）")
    @RequestMapping(value = "/repair-plans/{planId}/approval-challenge", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> approvalChallenge(@PathVariable("planId") long planId) {
        UserDto user = currentUser();
        if (user == null) {
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!AiOperationsPermission.granted(user)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, AiOperationsPermission.denyMessage());
        }
        final String subject = user.getUsername();
        try {
            Map<String, Object> plan = readPlanRow(planId);
            if (plan == null) {
                return CommonResult.failed(PLAN_NOT_FOUND);
            }
            int version = number(plan.get("version"));
            String digest = gateway.commandDigest(planId, str(plan.get("action")));
            if (digest == null || digest.isEmpty()) {
                return conflict("OPS_DIGEST_UNCOMPUTABLE", "命令摘要不可重算 ⇒ ⛔ 不签发审批挑战");
            }
            String token = "AC-" + UUID.randomUUID().toString().replace("-", "");
            long expiresAt = System.currentTimeMillis() + challengeTtlSeconds * 1000L;
            // 绑定：Sa-Token 主体 + plan_id + version + 命令摘要 + TTL（⛔ 存 ops 表 —— 同库可读即可伪造/复用）
            String value = subject + "|" + planId + "|" + version + "|" + digest + "|" + expiresAt;
            redis.opsForValue().set(CHALLENGE_KEY_PREFIX + token, value, challengeTtlSeconds, TimeUnit.SECONDS);

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("action", plan.get("action"));
            summary.put("order_id", plan.get("order_id_raw"));
            summary.put("order_sn", plan.get("order_sn_raw"));
            summary.put("amount", plan.get("amount_raw"));
            summary.put("currency", plan.get("currency_raw"));
            summary.put("preconditions", parseJsonList(plan.get("preconditions")));

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("confirmation_token", token);
            data.put("expires_in", challengeTtlSeconds);
            data.put("command_summary", summary);
            data.put("command_digest", digest.substring(0, Math.min(8, digest.length())));
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("CHALLENGE_FAILED（详见服务端日志）", e);
            return CommonResult.failed("CHALLENGE_FAILED");
        }
    }

    @Operation(summary = "批准计划（二次确认令牌 + Sa-Token 身份；CALL ops_approve_plan）")
    @RequestMapping(value = "/repair-plans/{planId}/approve", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> approve(
            @PathVariable("planId") long planId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) Map<String, Object> body) {
        UserDto user = currentUser();
        if (user == null) {
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!AiOperationsPermission.granted(user)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, AiOperationsPermission.denyMessage());
        }
        final String approver = user.getUsername();
        try {
            Map<String, Object> plan = readPlanRow(planId);
            if (plan == null) {
                return CommonResult.failed(PLAN_NOT_FOUND);
            }
            // 🔴 二次确认：令牌必填；⛔ `confirmed:true` 这类客户端布尔不作通过条件（卡 v1.16 ⑳㉑）
            String token = body == null ? null : str(body.get("confirmation_token"));
            // 🔴 R2（B-17）：契约要求、前端也提交的审批说明 —— 原先被静默丢弃。
            //    过程 `ops_approve_plan` 的 detail 只有 plan_id/version/approver/digest（无 comment 形参），
            //    所以批准成功后另落一条 NOTE 审计行（见 persistApprovalComment；⛔ 不改过程 ⇒ 本批零 DDL）。
            String comment = body == null ? null : str(body.get("comment"));
            if (token == null || token.isBlank()) {
                return conflict("OPS_APPROVAL_CHALLENGE_MISSING",
                        "自报布尔/无令牌一律不构成二次确认；须先 GET /approval-challenge 取得令牌");
            }
            // 原子消费（GETDEL 一趟 Lua）；已消费/过期/不存在 ⇒ null
            String consumed = consumeChallenge(token);
            if (consumed == null) {
                return conflict("OPS_APPROVAL_CHALLENGE_INVALID", "令牌不存在/已消费/已过期");
            }
            String[] parts = consumed.split("\\|", -1);
            if (parts.length != 5) {
                return conflict("OPS_APPROVAL_CHALLENGE_INVALID", "令牌载荷形状非法");
            }
            long boundPlanId;
            int boundVersion;
            long boundExpires;
            try {
                boundPlanId = Long.parseLong(parts[1]);
                boundVersion = Integer.parseInt(parts[2]);
                boundExpires = Long.parseLong(parts[4]);
            } catch (NumberFormatException e) {
                return conflict("OPS_APPROVAL_CHALLENGE_INVALID", "令牌载荷数字非法");
            }
            String boundSubject = parts[0];
            String boundDigest = parts[3];
            int version = number(plan.get("version"));
            // ① 跨主体 ② 过期 ③ plan_id 不符 ④ version 不符 ⑤ 命令摘要不符 —— 逐条拒（卡 v1.16 ⑳）
            if (!approver.equals(boundSubject)) {
                return conflict("OPS_APPROVAL_CHALLENGE_SUBJECT_MISMATCH", "令牌主体不是当前登录者");
            }
            if (System.currentTimeMillis() > boundExpires) {
                return conflict("OPS_APPROVAL_CHALLENGE_EXPIRED", "令牌已过期");
            }
            if (boundPlanId != planId) {
                return conflict("OPS_APPROVAL_CHALLENGE_INVALID", "令牌绑定的 plan_id 不符");
            }
            if (boundVersion != version) {
                return conflict("OPS_PLAN_VERSION_MISMATCH", "签发后计划 version 变化 ⇒ 旧挑战不可用");
            }
            String currentDigest = gateway.commandDigest(planId, str(plan.get("action")));
            if (currentDigest == null || !currentDigest.equals(boundDigest)) {
                return conflict("OPS_PLAN_STALE", "签发后命令摘要变化 ⇒ 关键内容变化必须 version+1 重走审批");
            }
            // ⑤ 才 CALL 批准过程（四列一原子 + 资格消费由过程内部完成）
            Map<String, Object> result = callProc("{CALL ops_approve_plan(?,?,?,?)}", planId, version, approver,
                    gateway.schemaVersionOf(str(plan.get("action"))));
            String rc = result == null ? null : str(result.get("result_code"));
            if ("APPROVED".equals(rc)) {
                LOGGER.info("approve 成功（plan_id={}，approver={}，idempotency_key={}）", planId, approver, idempotencyKey);
                persistApprovalComment(planId, version, plan, approver, comment);
                return CommonResult.success(result);
            }
            return new CodeResult<>(409L, rc == null ? "OPS_APPROVE_FAILED" : rc, result);
        } catch (SQLException e) {
            LOGGER.error("APPROVE_FAILED（详见服务端日志）", e);
            return CommonResult.failed("APPROVE_FAILED");
        }
    }

    @Operation(summary = "驳回计划（CALL ops_plan_transition 3→11）")
    @RequestMapping(value = "/repair-plans/{planId}/reject", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> reject(
            @PathVariable("planId") long planId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) Map<String, Object> body) {
        UserDto user = currentUser();
        if (user == null) {
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!AiOperationsPermission.granted(user)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, AiOperationsPermission.denyMessage());
        }
        final String actor = user.getUsername();
        String reason = body == null ? null : str(body.get("reason"));
        if (reason == null || reason.isBlank()) {
            return new CodeResult<>(400L, "OPS_REJECT_REASON_REQUIRED: 驳回理由必填", null);
        }
        try {
            Map<String, Object> plan = readPlanRow(planId);
            if (plan == null) {
                return CommonResult.failed(PLAN_NOT_FOUND);
            }
            Map<String, Object> result = callProc("{CALL ops_plan_transition(?,?,?,?,?)}",
                    planId, 3, 11, actor, reason);
            String rc = result == null ? null : str(result.get("result_code"));
            if ("TRANSITIONED".equals(rc)) {
                LOGGER.info("reject 成功（plan_id={}，actor={}，idempotency_key={}）", planId, actor, idempotencyKey);
                return CommonResult.success(result);
            }
            return new CodeResult<>(409L, rc == null ? "OPS_REJECT_FAILED" : rc, result);
        } catch (SQLException e) {
            LOGGER.error("REJECT_FAILED（详见服务端日志）", e);
            return CommonResult.failed("REJECT_FAILED");
        }
    }

    @Operation(summary = "受理执行（委托 OpsRepairGateway；202=已受理 ≠ 修复成功）")
    @RequestMapping(value = "/repair-plans/{planId}/execute", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<CommonResult<Map<String, Object>>> execute(
            @PathVariable("planId") long planId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestHeader(value = "X-Request-Id", required = false) String requestId,
            @RequestBody(required = false) Map<String, Object> body) {
        UserDto user = currentUser();
        if (user == null) {
            return ResponseEntity.ok(CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态"));
        }
        if (!AiOperationsPermission.granted(user)) {
            return ResponseEntity.ok(CommonResult.failed(ResultCode.FORBIDDEN, AiOperationsPermission.denyMessage()));
        }
        // 🔴 If-Match 必带（04 §A4）：版本未绑定的旧审批不可用，⛔ 不回落成"读当前版本就当匹配"
        Integer expectedVersion = parseIfMatch(ifMatch);
        if (expectedVersion == null) {
            return ResponseEntity.ok(conflict("OPS_IF_MATCH_REQUIRED", "execute 必带 If-Match: <plan.version>"));
        }
        String precheckId = body == null ? null : str(body.get("precheck_id"));
        final String actor = user.getUsername();

        OpsRepairGateway.Outcome outcome =
                gateway.execute(planId, expectedVersion, precheckId, actor, idempotencyKey, requestId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("execution_id", outcome.executionId);
        data.put("execution_status", outcome.executionStatus);
        data.put("outcome_code", outcome.outcomeCode);
        data.put("result_code", outcome.resultCode);
        data.put("message", outcome.message);
        // WO-4：受理 202 带 Location（执行终态走 GET /ops/executions/{id}）；非 202 的 code 由
        // OpsHttpStatusAdvice 统一翻成真状态码（这里给 200 壳，body 里的 code 仍是契约）
        ResponseEntity.BodyBuilder builder = outcome.code == 202
                ? ResponseEntity.status(org.springframework.http.HttpStatus.ACCEPTED)
                        .header("Location", "/ops/executions/" + outcome.executionId)
                : ResponseEntity.ok();
        return builder.body(new CodeResult<>(outcome.code, outcome.resultCode, data));
    }

    // ------------------------------------------------------------------
    // 审批挑战：原子消费
    // ------------------------------------------------------------------

    private String consumeChallenge(String token) {
        try {
            return redis.execute(GETDEL, List.of(CHALLENGE_KEY_PREFIX + token));
        } catch (Exception e) {
            LOGGER.error("审批挑战消费失败（Redis 不可达）：{}: {}", e.getClass().getSimpleName(), e.getMessage());
            return null;   // 失败关闭：取不到令牌 ⇒ 拒批（⛔ 不回落成"无令牌也放行"）
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private UserDto currentUser() {
        return umsAdminService.getCurrentUserDto();
    }

    /**
     * 🔴 R2（B-17）：把审批说明落进审计（`action=NOTE`，`detail.about=APPROVE`）。
     *
     * <p>为什么另起一行而不是改过程：{@code ops_approve_plan} 的入参里没有 comment，过程 detail 只有
     * plan_id/version/approver/digest —— 要把 comment 塞进那条 APPROVE 行必须改过程体（DDL，走 D92 四步）
     * ⇒ 本批不改库，改为批准成功后再落一条独立的 NOTE 行（审计表本就只增不改；action 取值在
     * {@code upgrade-ops-tables.sql:169} 的登记集内）。
     *
     * <p>失败语义：批准**已经生效**（过程已提交），评论落库失败只能告警，⛔ 不回滚批准、⛔ 不把 200 改 500。
     * {@code event_key} 按「计划+版本+人」造（同一版本的批准只可能成功一次）⇒ 重放撞唯一键即天然幂等。
     */
    private void persistApprovalComment(long planId, int version, Map<String, Object> plan,
                                        String approver, String comment) {
        if (comment == null || comment.isBlank()) {
            return;
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO ops_audit_event (incident_id, actor, action, before_state, after_state,"
                             + " detail, event_key) VALUES (?,?,?,?,?,CAST(? AS JSON),?)")) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("plan_id", planId);
            detail.put("version", version);
            detail.put("approver", approver);
            detail.put("comment", comment);
            detail.put("about", "APPROVE");
            ps.setLong(1, number(plan.get("incident_id")));
            ps.setString(2, approver);
            ps.setString(3, "NOTE");
            ps.setString(4, "4");
            ps.setString(5, "4");
            ps.setString(6, JSONUtil.toJsonStr(detail));
            ps.setString(7, "plan:" + planId + ":APPROVE_COMMENT:" + approver + ":v" + version);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOGGER.warn("审批说明落审计失败（批准已生效，不回滚；plan_id={}，approver={}）：{}",
                    planId, approver, e.getMessage());
        }
    }

    private Map<String, Object> readPlanRow(long planId) throws SQLException {
        return jdbcOne("SELECT p.id, p.incident_id, p.version, p.action, p.risk_level, p.status, p.approval_eligible,"
                + " p.approved_by, p.approved_command_digest, p.reason, p.preconditions, p.params,"
                + " p.create_time, p.update_time, i.incident_no, i.status AS incident_status,"
                + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.order_id')) AS order_id_raw,"
                + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.order_sn')) AS order_sn_raw,"
                + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.amount')) AS amount_raw,"
                + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.currency')) AS currency_raw"
                + " FROM ops_repair_plan p LEFT JOIN ops_incident i ON i.id = p.incident_id WHERE p.id = ?", planId);
    }

    private List<Map<String, Object>> levels() {
        List<Map<String, Object>> levels = new ArrayList<>();
        levels.add(level(0, "L0", "read_only", "只读诊断"));
        levels.add(level(1, "L1", "auto", "低风险可自动（需开关 + 审计）"));
        levels.add(level(2, "L2", "approval_required", "人工审批后执行"));
        levels.add(level(3, "L3", "forbidden", "禁止自主执行（人工/线下）"));
        return levels;
    }

    private static Map<String, Object> level(int value, String code, String mode, String desc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", value);
        m.put("code", code);
        m.put("mode", mode);
        m.put("desc", desc);
        return m;
    }

    private static Map<String, Object> check(String name, boolean passed, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("passed", passed);
        m.put("detail", detail);
        return m;
    }

    /** 从注册表取某动作视图（`document/ops/actions.yaml` 唯一真源；⛔ 不在本类养第二份清单，04 §A6）。未注册 ⇒ null。 */
    private Map<String, Object> findRegisteredAction(String action) {
        if (action == null || action.isBlank()) {
            return null;
        }
        for (Map<String, Object> item : actionRegistry.list()) {
            if (action.equals(str(item.get("name")))) {
                return item;
            }
        }
        return null;
    }

    private static String actionDetail(String action, Map<String, Object> registered) {
        if (registered == null) {
            return "action=" + action + "；未注册";
        }
        return "action=" + action + "；enabled=" + registered.get("enabled")
                + "；status=" + str(registered.get("status"));
    }

    private static String entryName(Object entry) {
        if (entry instanceof Map) {
            Object name = ((Map<?, ?>) entry).get("name");
            if (name == null) {
                name = ((Map<?, ?>) entry).get("field");
            }
            if (name != null) {
                return String.valueOf(name);
            }
        }
        return String.valueOf(entry);
    }

    /**
     * MO-D104-WO-5：`verify_result` 的落库形状是 `[{invariant_id, pass:"pass"|"fail", actual}]`
     * （`OpsRepairVerifier.InvariantReading` 的历史形状），而 04 v1.20 的**读面契约**是 `pass: boolean`
     * —— 前端把字符串 `"fail"` 当 truthy 会把「校验没过」渲染成「校验过了」。
     *
     * <p>只改读面：裸列 `verify_result` 仍原样回（诊断用），`verify_result_parsed` 逐条把 `pass` 翻成布尔。
     * ⛔ 不改落库方与历史行（改存储形状会波及验证器与既有 execution 行）。
     */
    static Object normalizeVerifyResult(Object parsed) {
        if (parsed instanceof JSONArray) {
            for (Object item : (JSONArray) parsed) {
                if (item instanceof JSONObject) {
                    JSONObject obj = (JSONObject) item;
                    Object raw = obj.get("pass");
                    if (raw != null && !(raw instanceof Boolean)) {
                        obj.set("pass", "pass".equalsIgnoreCase(String.valueOf(raw)));
                    }
                }
            }
        }
        return parsed;
    }

    private static JSON parseJson(Object text) {
        if (text == null) {
            return null;
        }
        String s = String.valueOf(text).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return JSONUtil.parse(s);
        } catch (Exception e) {
            return null;
        }
    }

    private static List<Object> parseJsonList(Object text) {
        List<Object> out = new ArrayList<>();
        JSON parsed = parseJson(text);
        if (parsed instanceof JSONArray) {
            out.addAll((JSONArray) parsed);
        } else if (parsed instanceof JSONObject) {
            JSONObject obj = (JSONObject) parsed;
            for (String key : obj.keySet()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", key);
                item.put("value", obj.get(key));
                out.add(item);
            }
        }
        return out;
    }

    private static String statusName(int status) {
        switch (status) {
            case 1: return "PLAN_READY";
            case 2: return "PRECHECKED";
            case 3: return "AWAITING_APPROVAL";
            case 4: return "APPROVED";
            case 5: return "EXECUTING";
            case 6: return "VERIFYING";
            case 7: return "RESOLVED";
            case 8: return "FAILED";
            case 9: return "ESCALATED";
            case 10: return "STALE";
            case 11: return "REJECTED";
            default: return "UNKNOWN(" + status + ")";
        }
    }

    private static Integer parseIfMatch(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String s = header.trim();
        if (s.startsWith("W/")) {
            s = s.substring(2).trim();
        }
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).trim();
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String describe(Map<String, Object> result) {
        if (result == null) {
            return "无结果集";
        }
        return str(result.get("result_code")) + "｜" + str(result.get("reason"));
    }

    private CommonResult<Map<String, Object>> conflict(String code, String message) {
        return new CodeResult<>(409L, code, messageMap(code, message));
    }

    private static Map<String, Object> messageMap(String code, String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("result_code", code);
        data.put("message", message);
        return data;
    }

    private static CommonPage<Map<String, Object>> page(Integer pageNum, Integer pageSize, Long total,
                                                        List<Map<String, Object>> rows) {
        CommonPage<Map<String, Object>> page = new CommonPage<>();
        page.setPageNum(pageNum);
        page.setPageSize(pageSize);
        page.setTotal(total == null ? 0L : total);
        page.setTotalPage((int) Math.ceil((total == null ? 0L : total) / (double) pageSize));
        page.setList(rows);
        return page;
    }

    // ------------------------------------------------------------------
    // 裸 JDBC（ops_* 表无 MBG 映射；占位符 + 静态 SQL 片段）
    // ------------------------------------------------------------------

    private List<Map<String, Object>> jdbcQuery(String sql, List<Object> args) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                return readRows(rs);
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

    private Long jdbcScalar(String sql, List<Object> args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(sql, args);
        if (rows.isEmpty()) {
            return 0L;
        }
        Object value = rows.get(0).values().iterator().next();
        return value == null ? 0L : ((Number) value).longValue();
    }

    /** CALL 过程：读首个结果集的第一行（列名→小写键）。 */
    private Map<String, Object> callProc(String call, Object... args) throws SQLException {
        try (Connection c = dataSource.getConnection();
             CallableStatement cs = c.prepareCall(call)) {
            for (int i = 0; i < args.length; i++) {
                cs.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = cs.executeQuery()) {
                List<Map<String, Object>> rows = readRows(rs);
                return rows.isEmpty() ? null : rows.get(0);
            }
        }
    }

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

    private static int number(Object v) {
        return v == null ? 0 : ((Number) v).intValue();
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    /**
     * 信封：HTTP 200 + body {@code code}（本仓统一失败体）。{@link CommonResult} 的构造子是 {@code protected}
     * ⇒ 跨包要子类才能带自定义 code + data（202 已受理 / 409 / 423）。
     */
    private static final class CodeResult<T> extends CommonResult<T> {
        CodeResult(long code, String message, T data) {
            super(code, message, data);
        }
    }
}
