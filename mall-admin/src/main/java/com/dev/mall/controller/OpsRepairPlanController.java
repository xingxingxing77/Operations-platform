package com.dev.mall.controller;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.json.JSON;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.OpsPermissionChecker;
import com.dev.mall.component.MallAiOpsClient;
import com.dev.mall.component.OpsRepairGateway;
import com.dev.mall.ops.ActionRegistry;
import com.dev.mall.service.UmsAdminService;
import com.fasterxml.jackson.databind.ObjectMapper;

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
import org.springframework.http.HttpStatus;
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
 * MallOps 修复计划与审批接口。
 *
 * <p>提供修复计划的列表与详情、预检、审批挑战、批准、驳回、执行受理、人工建计划代理，
 * 以及执行记录、审计轨迹和策略回显，共 12 个端点。整类由 {@code mall.ops.enabled=true} 控制：
 * 开关关闭时路由不注册，请求按 404 处理。
 *
 * <p>关键约束：
 * <ul>
 *   <li>操作者身份只从登录态取（Sa-Token，经 {@link UmsAdminService#getCurrentUserDto()}），
 *       请求体自报的身份字段一律忽略；客户端传来的 {@code confirmed:true} 也不构成任何通过条件。</li>
 *   <li>审批的二次确认由服务端签发一次性挑战：{@code GET /ops/repair-plans/{planId}/approval-challenge}
 *       把登录主体、计划、版本、命令摘要和过期时间写进 Redis，键名 {@code mall:ops:approval-challenge:}，
 *       值形如 {@code subject|plan_id|version|digest|expiresAt}。{@code approve} 用一次 Lua 脚本
 *       原子地取出并删除令牌，避免并发请求用同一令牌批准两次。</li>
 *   <li>计划状态只通过存储过程 {@code ops_approve_plan} 和 {@code ops_plan_transition} 推进，
 *       本类不直接更新计划和执行记录表（数据库写账号对计划表没有 UPDATE 权限）。唯一的直接写入是
 *       批准成功后追加一条 {@code action=NOTE} 的审计记录，用来保存审批说明；审计表只增不改。</li>
 *   <li>执行编排在 {@link OpsRepairGateway}：{@code execute} 只做权限校验、请求头解析和委托。</li>
 *   <li>人工建计划口 {@code POST /ops/incidents/{incidentNo}/repair-plans} 只做代理：计划仍由
 *       mall-ai 的起草服务写入（admin 对 plan 无 INSERT），本类不直插计划表。</li>
 *   <li>{@code /ops/policy} 的动作清单只从 {@link ActionRegistry#list()} 取，不在本类维护第二份。</li>
 * </ul>
 *
 * <p>权限边界：写接口和审批挑战接口要求运营权限；列表、详情、执行记录、审计轨迹和策略这些只读接口
 * 不校验运营权限，与事件只读接口保持一致。{@code execute} 必须带 {@code If-Match} 指定审批时的计划版本，
 * 缺失时返回 409，不会退化成拿当前版本当作匹配。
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

    /** 审批挑战令牌的 Redis 键前缀。令牌不写数据库：能读库的人就能读到并复用令牌。 */
    static final String CHALLENGE_KEY_PREFIX = "mall:ops:approval-challenge:";

    /** 原子消费：GET 与 DEL 在同一次 Lua 调用内完成，拆成先查后删会让并发请求各批准一次。 */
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
    private MallAiOpsClient aiOpsClient;
    @Autowired
    private ObjectMapper objectMapper;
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
    // 只读接口
    // ------------------------------------------------------------------

    /** 分页查询修复计划，可按状态和事件编号筛选；只读接口，不校验运营权限。 */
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
            // 列表要回传发起人，因此必须取 p.created_by；计划表一直有这一列，漏取会让页面无法显示发起人。
            // 时间列名是 create_time（ops 相关表统一如此），不要写成 created_at。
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

    /** 计划详情：计划本体、前置条件、参数、是否需要人工审批以及状态变更轨迹。 */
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
            // 把“该动作是否需要人工审批”一并返回：免审批的低风险动作会停在 PRECHECKED(2) 等执行，
            // 页面若只认 APPROVED(4) 就永远点不到这类计划。动作未注册时按需要审批处理，不猜成免审批。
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

    /** 分页查询执行记录，可按计划和执行状态筛选。 */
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

    /** 执行记录详情，附带解析后的预检结果、前后状态和校验结果。 */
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

    /** 分页查询审计轨迹，可按操作者、动作和时间范围筛选。 */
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

    /** 回显风险档位、自动执行上限、超时阈值和动作注册表。 */
    @Operation(summary = "MallOps 策略回显（L0-L3 档位 + 阈值 + 动作注册表）")
    @RequestMapping(value = "/policy", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> policy() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("levels", levels());
        data.put("max_auto_level", maxAutoLevel);
        data.put("stale_minutes", staleMinutes);
        data.put("grace_minutes", graceMinutes);
        // 动作清单只从注册表取（document/ops/actions.yaml 是唯一来源），不在代码里维护第二份副本
        data.put("actions", actionRegistry.list());
        return CommonResult.success(data);
    }

    // ------------------------------------------------------------------
    // 写接口（先校验后台登录态与运营权限）
    // ------------------------------------------------------------------

    /** 执行前预检：重读权威状态逐条核验，全部通过后按状态机推进并签发预检令牌。 */
    @Operation(summary = "执行前预检：服务端重读权威状态逐条核验并签发 precheck 令牌")
    @RequestMapping(value = "/repair-plans/{planId}/precheck", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> precheck(@PathVariable("planId") long planId,
                                                      @RequestHeader(value = "X-Request-Id", required = false) String requestId) {
        UserDto user = currentUser();
        if (user == null) {
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!OpsPermissionChecker.granted(user, OpsPermissionChecker.Kind.APPROVE)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, OpsPermissionChecker.denyMessage());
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

            // 第一项：动作已注册且处于启用状态。注册不等于允许执行；查不到或 enabled=false 都记入阻塞原因，
            // 并且不签发预检令牌，执行接口拿不到令牌就无法继续。
            String action = str(plan.get("action"));
            Map<String, Object> registeredAction = findRegisteredAction(action);
            boolean actionOk = registeredAction != null && Boolean.TRUE.equals(registeredAction.get("enabled"));
            checks.add(check("action_registered_and_enabled", actionOk, actionDetail(action, registeredAction)));
            if (!actionOk) {
                blocking.add(registeredAction == null
                        ? "动作未注册（不在 document/ops/actions.yaml）：" + action
                        : "动作未启用（enabled=false，status=" + str(registeredAction.get("status")) + "）：" + action);
            }

            // 第二项：计划状态允许预检。1 起草、2 已预检、3 待审、4 已批都可以发令牌；5 之后已进入执行或终态。
            boolean statusOk = status >= 1 && status <= 4;
            checks.add(check("plan_status_precheckable", statusOk, "status_name=" + statusName(status)));
            if (!statusOk) {
                blocking.add("计划当前状态不接受预检：" + statusName(status));
            }

            // 第三项：关联事件仍在进行（2 IN_PROGRESS / 3 WAITING_REPAIR）。
            int incidentStatus = number(plan.get("incident_status"));
            boolean incidentOk = incidentStatus == 2 || incidentStatus == 3;
            checks.add(check("incident_active", incidentOk, "incident_status=" + incidentStatus));
            if (!incidentOk) {
                blocking.add("incident 不在进行态（status=" + incidentStatus + "）");
            }

            // 第四项：命令摘要可重算。摘要只由数据库函数给出，保证同一命令总是得到同一摘要。
            String digest = gateway.commandDigest(planId, str(plan.get("action")));
            boolean digestOk = digest != null && !digest.isEmpty();
            checks.add(check("command_digest_computable", digestOk,
                    digestOk ? "digest_prefix=" + digest.substring(0, Math.min(8, digest.length())) : "不可重算"));
            if (!digestOk) {
                blocking.add("命令摘要重算失败（规则形状不符）");
            }

            // 第五项：回显计划生成时记录的前置条件快照；逐条权威重验在执行阶段由下游完成。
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

            // 预检通过后按状态机推进：1→2；免审批的低风险动作到此为止，3、4 保持不变。
            // 需要审批的动作继续 2→3 进入待审。免审批动作不进入待审，执行时由数据库侧
            // 允许“2→5 且风险等级为 1”的迁移放行。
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

    /** 签发一次性审批挑战令牌，绑定当前登录者、计划版本和命令摘要。 */
    @Operation(summary = "审批挑战签发（服务端绑主体 + 计划 + 摘要的一次性令牌）")
    @RequestMapping(value = "/repair-plans/{planId}/approval-challenge", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> approvalChallenge(@PathVariable("planId") long planId) {
        UserDto user = currentUser();
        if (user == null) {
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!OpsPermissionChecker.granted(user, OpsPermissionChecker.Kind.APPROVE)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, OpsPermissionChecker.denyMessage());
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
            // 挑战绑定登录主体、计划、版本、命令摘要和过期时间；不写数据库，避免能读库的人伪造或复用令牌。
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

    /** 批准计划：核对并原子消费挑战令牌后调用存储过程，批准成功后追加审批说明。 */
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
        if (!OpsPermissionChecker.granted(user, OpsPermissionChecker.Kind.APPROVE)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, OpsPermissionChecker.denyMessage());
        }
        final String approver = user.getUsername();
        try {
            Map<String, Object> plan = readPlanRow(planId);
            if (plan == null) {
                return CommonResult.failed(PLAN_NOT_FOUND);
            }
            // 二次确认只认服务端签发的令牌；客户端自报的 confirmed:true 之类布尔值一律不作为通过条件。
            String token = body == null ? null : str(body.get("confirmation_token"));
            // 审批说明是契约字段，但批准过程只接收计划、版本、审批人和摘要，没有 comment 形参，
            // 因此批准成功后单独追加一条 NOTE 审计记录保存它，避免为此修改存储过程。
            String comment = body == null ? null : str(body.get("comment"));
            if (token == null || token.isBlank()) {
                return conflict("OPS_APPROVAL_CHALLENGE_MISSING",
                        "自报布尔/无令牌一律不构成二次确认；须先 GET /approval-challenge 取得令牌");
            }
            // 原子消费令牌；已消费、已过期或不存在都返回 null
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
            // 逐条核对令牌绑定：主体、有效期、计划、版本、命令摘要，任一不符即拒绝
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
            // 全部绑定校验通过后才调用批准过程；版本比对与审批资格消费由过程内部原子完成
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

    /** 驳回计划：从待审状态迁到已驳回，驳回理由必填。 */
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
        if (!OpsPermissionChecker.granted(user, OpsPermissionChecker.Kind.APPROVE)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, OpsPermissionChecker.denyMessage());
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

    /** 受理执行：校验权限与 If-Match 后委托给网关；返回 202 只表示已受理，不代表修复成功。 */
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
        if (!OpsPermissionChecker.granted(user, OpsPermissionChecker.Kind.EXECUTE)) {
            return ResponseEntity.ok(CommonResult.failed(ResultCode.FORBIDDEN, OpsPermissionChecker.denyMessage()));
        }
        // If-Match 必带：执行必须绑定审批时的计划版本；缺失直接拒绝，不拿当前版本顶替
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
        // 受理成功返回 202 并带 Location，执行终态通过 GET /ops/executions/{id} 查询；
        // 其他状态码由 OpsHttpStatusAdvice 统一转换，这里统一给 200 外壳，body 里的 code 才是契约值
        ResponseEntity.BodyBuilder builder = outcome.code == 202
                ? ResponseEntity.status(org.springframework.http.HttpStatus.ACCEPTED)
                        .header("Location", "/ops/executions/" + outcome.executionId)
                : ResponseEntity.ok();
        return builder.body(new CodeResult<>(outcome.code, outcome.resultCode, data));
    }

    // ------------------------------------------------------------------
    // P1-1 人工建计划：admin 代理 mall-ai 起草服务
    // ------------------------------------------------------------------

    /** 人工选动作建计划；本类只代理，计划写入仍在 mall-ai（admin 对 plan 无 INSERT）。 */
    @Operation(summary = "人工发起修复计划（代理 mall-ai 起草；admin 无 INSERT）")
    @RequestMapping(value = "/incidents/{incidentNo}/repair-plans", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> createManualPlan(
            @PathVariable("incidentNo") String incidentNo,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) Map<String, Object> body) {
        UserDto user = currentUser();
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(opsDenied(401, "OPS_LOGIN_REQUIRED: 未取到后台登录态"));
        }
        if (!OpsPermissionChecker.granted(user, OpsPermissionChecker.Kind.APPROVE)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(opsDenied(403, OpsPermissionChecker.denyMessage()));
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return ResponseEntity.badRequest().body(opsDenied(400, "IDEMPOTENCY_KEY_REQUIRED"));
        }
        final String actor = "admin:" + StpUtil.getLoginIdAsString();
        return proxyManualPlan(() -> aiOpsClient.draftPlan(actor, incidentNo, idempotencyKey, body));
    }

    private Map<String, Object> opsDenied(int code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", message);
        m.put("data", null);
        return m;
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map<String, Object>> proxyManualPlan(ManualPlanCall call) {
        MallAiOpsClient.AiResponse r;
        try {
            r = call.execute();
        } catch (Exception e) {
            LOGGER.warn("人工建计划代理不可用：{}", e.getClass().getSimpleName());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("reason", "plan-draft-proxy-unavailable");
            data.put("message", "人工建计划代理不可用");
            Map<String, Object> denied = new LinkedHashMap<>();
            denied.put("code", 503);
            denied.put("message", "人工建计划代理不可用");
            denied.put("data", data);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(denied);
        }
        ResponseEntity.BodyBuilder b = ResponseEntity.status(r.status());
        if (r.location() != null) {
            b.header("Location", r.location());
        }
        Map<String, Object> payload = objectMapper.convertValue(r.body(), Map.class);
        return b.body(payload);
    }

    @FunctionalInterface
    private interface ManualPlanCall {
        MallAiOpsClient.AiResponse execute() throws Exception;
    }

    // ------------------------------------------------------------------
    // 审批挑战：原子消费
    // ------------------------------------------------------------------

    /**
     * 取出并删除审批挑战令牌，保证同一令牌只能被消费一次。
     *
     * <p>Redis 不可达时返回 null，调用方按拒绝处理，不会退化成无令牌也放行。
     */
    private String consumeChallenge(String token) {
        try {
            return redis.execute(GETDEL, List.of(CHALLENGE_KEY_PREFIX + token));
        } catch (Exception e) {
            LOGGER.error("审批挑战消费失败（Redis 不可达）：{}: {}", e.getClass().getSimpleName(), e.getMessage());
            return null;   // 取不到令牌就按拒绝处理，不能退化成放行
        }
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    private UserDto currentUser() {
        return umsAdminService.getCurrentUserDto();
    }

    /**
     * 把审批说明追加成一条审计记录（{@code action=NOTE}，{@code detail.about=APPROVE}）。
     *
     * <p>批准过程没有 comment 入参，detail 里只有计划、版本、审批人和摘要；要把说明并入批准记录
     * 就得修改存储过程，因此改为在批准成功后再追加一条独立记录。审计表只增不改，action 的取值
     * 也在既有枚举范围内。
     *
     * <p>失败语义：此时批准已经生效，审批说明写入失败只记录告警，不回滚批准，也不把成功响应改成 500。
     * {@code event_key} 由计划、版本和审批人拼成，同一版本只能批准一次，重放会撞唯一键，因此天然幂等。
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

    /** 读取计划及关联事件的当前状态，供预检和审批判断使用。 */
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

    /** 风险档位定义：L0 只读、L1 低风险可自动、L2 需人工审批、L3 禁止自主执行。 */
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

    /** 从动作注册表取动作定义；未注册返回 null，调用方按不可执行处理。 */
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

    /** 取前置条件条目的名称：优先 name，其次 field，都没有时用整个条目。 */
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
     * 把 {@code verify_result} 中历史遗留的字符串 pass 值规范成布尔，供读接口返回。
     *
     * <p>存储形状是 {@code [{invariant_id, pass:"pass"|"fail", actual}]}，而读接口约定 {@code pass}
     * 是布尔值：前端把字符串 {@code "fail"} 当作真值，会把校验未通过渲染成通过，因此逐条转换。
     *
     * <p>只改读取侧：原始列 {@code verify_result} 仍原样返回供诊断，写入方和历史记录都不动，
     * 以免影响验证器和已有执行记录。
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

    /** 解析 JSON 文本；空值或格式非法都返回 null，由调用方按缺省处理。 */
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

    /** 把 JSON 值规范成列表：数组原样展开，对象转成 name/value 条目。 */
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

    /** 计划状态码到名称的映射，用于返回值和日志。 */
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

    /** 解析 If-Match 头中的版本号；支持 W/ 前缀和引号包裹，解析失败返回 null。 */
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

    /** 把存储过程返回整理成“结果码｜原因”，用于冲突响应。 */
    private static String describe(Map<String, Object> result) {
        if (result == null) {
            return "无结果集";
        }
        return str(result.get("result_code")) + "｜" + str(result.get("reason"));
    }

    /** 构造 409 冲突响应，body 中带机器可读的 result_code。 */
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
    // 裸 JDBC：ops_* 表没有 MyBatis 生成器映射，SQL 用占位符加静态片段拼接
    // ------------------------------------------------------------------

    /** 执行查询，把每行转成“列名小写 → 值”的有序映射。 */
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

    /** 查询单行；没有结果返回 null。 */
    private Map<String, Object> jdbcOne(String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 查询单个计数；没有结果按 0 处理。 */
    private Long jdbcScalar(String sql, List<Object> args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(sql, args);
        if (rows.isEmpty()) {
            return 0L;
        }
        Object value = rows.get(0).values().iterator().next();
        return value == null ? 0L : ((Number) value).longValue();
    }

    /** 调用存储过程，取首个结果集的第一行，列名统一转小写作为键。 */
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

    private static int number(Object v) {
        return v == null ? 0 : ((Number) v).intValue();
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    /**
     * 响应信封：HTTP 200 加 body 中的 code，与其他接口的失败体保持一致。
     * {@link CommonResult} 的构造子是 protected，跨包只能靠子类携带自定义 code 和 data（如 202、409、423）。
     */
    private static final class CodeResult<T> extends CommonResult<T> {
        CodeResult(long code, String message, T data) {
            super(code, message, data);
        }
    }
}
