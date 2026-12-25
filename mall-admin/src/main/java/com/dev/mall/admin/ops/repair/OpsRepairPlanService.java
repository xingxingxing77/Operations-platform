package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.common.OpsViewNormals;

import cn.hutool.json.JSON;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.admin.shared.client.MallAiOpsClient;
import com.dev.mall.admin.ops.repair.OpsRepairGateway;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 修复计划与审批的业务层（F-P3-6 从 {@code OpsRepairPlanController} 原样搬出）。
 *
 * <p>负责六个只读口的查询编排与结果整形、预检的各项检查与状态迁移、审批挑战的一次性令牌、
 * 批准的令牌核对与过程调用、驳回、执行委托与人工建计划代理。SQL 在
 * {@link OpsRepairPlanRepository}；接口类只留取登录人、查权限与转交。
 *
 * <p>关键约束（与拆分前一致）：
 * <ul>
 *   <li>操作者身份由接口类从登录态取好传入，本类不调用 {@code StpUtil}/{@code getCurrentUserDto()}。</li>
 *   <li>审批的二次确认由服务端签发一次性挑战：登录主体、计划、版本、命令摘要和过期时间写进 Redis，
 *       键名 {@code mall:ops:approval-challenge:}，值形如 {@code subject|plan_id|version|digest|expiresAt}。
 *       {@code approve} 用一次 Lua 脚本原子地取出并删除令牌，避免并发请求用同一令牌批准两次。</li>
 *   <li>计划状态只通过存储过程 {@code ops_approve_plan} 和 {@code ops_plan_transition} 推进，
 *       本类不直接更新计划和执行记录表。唯一的直接写入是批准成功后追加一条 {@code action=NOTE}
 *       的审计记录；写失败只记告警，不回滚批准。</li>
 *   <li>两次过程调用各自开连接，不合并事务；审批说明的审计插入也单开一条连接。</li>
 *   <li>人工建计划口只做代理：计划仍由 mall-ai 的起草服务写入，本类不直插计划表。</li>
 *   <li>{@code /ops/policy} 的动作清单只从 {@link ActionRegistry#list()} 取，不维护第二份。</li>
 * </ul>
 *
 * <p>⚠️ 本类不做权限检查，也**只允许 {@code OpsRepairPlanController} 调用**：接口类必须先过
 * {@code OpsPermissionChecker} 的 APPROVE / EXECUTE 资源位。整个类由
 * {@code @ConditionalOnProperty(mall.ops.enabled=true)} 控制——它依赖的 {@link OpsRepairGateway}
 * 与 {@link ActionRegistry} 同样只在开关打开时创建，缺开关会让开关关闭的上下文启动失败。
 */
@Service
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsRepairPlanService {

    private static final Logger LOGGER = LoggerFactory.getLogger("com.dev.mall.admin.ops.repair.OpsRepairPlanController");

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

    private static final IErrorCode DOMAIN_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "REPAIR_PLAN_DOMAIN_INVALID: domain 只能是 A、B、C、D、E（严格大写）";
        }
    };

    private static final IErrorCode KEYWORD_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "REPAIR_PLAN_KEYWORD_INVALID: keyword 最长 64 字符";
        }
    };

    private static final IErrorCode RISK_LEVEL_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "REPAIR_PLAN_RISK_LEVEL_INVALID: riskLevel 必须是 0~3 的整数";
        }
    };

    private static final IErrorCode STAGE_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "REPAIR_PLAN_STAGE_INVALID: stage 必须是 waiting_precheck/waiting_approval/waiting_execute/"
                    + "pending_human/pending_my_action/in_progress/finished";
        }
    };

    private static final Set<String> STAGES = Set.of("waiting_precheck", "waiting_approval", "waiting_execute",
            "pending_human", "pending_my_action", "in_progress", "finished");

    private static final Map<Integer, String> PLAN_STATUS_LABELS = Map.ofEntries(
            Map.entry(1, "计划已就绪"), Map.entry(2, "预检通过"), Map.entry(3, "待你审批"),
            Map.entry(4, "已批准"), Map.entry(5, "执行中"), Map.entry(6, "验证中"),
            Map.entry(7, "已完成"), Map.entry(8, "执行失败"), Map.entry(9, "已升级"),
            Map.entry(10, "已过期"), Map.entry(11, "已驳回"));

    private static final Map<Integer, String> RUN_STATUS_LABELS = Map.of(
            1, "排队中", 2, "诊断中", 3, "诊断完成", 4, "诊断失败", 5, "证据不足", 6, "取消中", 7, "已取消");

    /** 审批挑战令牌的 Redis 键前缀。令牌不写数据库：能读库的人就能读到并复用令牌。 */
    static final String CHALLENGE_KEY_PREFIX = "mall:ops:approval-challenge:";

    /** 原子消费：GET 与 DEL 在同一次 Lua 调用内完成，拆成先查后删会让并发请求各批准一次。 */
    private static final String GETDEL_LUA =
            "local v = redis.call('GET', KEYS[1]); if v then redis.call('DEL', KEYS[1]) end; return v;";
    private static final DefaultRedisScript<String> GETDEL =
            new DefaultRedisScript<>(GETDEL_LUA, String.class);

    private final DataSource dataSource;
    private final OpsRepairPlanRepository repository;
    private final OpsRepairGateway gateway;
    private final ActionRegistry actionRegistry;
    private final MallAiOpsClient aiOpsClient;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final int maxAutoLevel;
    private final int staleMinutes;
    private final int graceMinutes;
    private final long challengeTtlSeconds;

    public OpsRepairPlanService(DataSource dataSource,
                                OpsRepairPlanRepository repository,
                                OpsRepairGateway gateway,
                                ActionRegistry actionRegistry,
                                MallAiOpsClient aiOpsClient,
                                ObjectMapper objectMapper,
                                StringRedisTemplate redis,
                                @Value("${mall.ops.repair.max-auto-level:1}") int maxAutoLevel,
                                @Value("${mall.ops.repair.stale-minutes:30}") int staleMinutes,
                                @Value("${mall.ops.detect.grace-minutes:30}") int graceMinutes,
                                @Value("${mall.ops.repair.approval-challenge-ttl-seconds:300}") long challengeTtlSeconds) {
        this.dataSource = dataSource;
        this.repository = repository;
        this.gateway = gateway;
        this.actionRegistry = actionRegistry;
        this.aiOpsClient = aiOpsClient;
        this.objectMapper = objectMapper;
        this.redis = redis;
        this.maxAutoLevel = maxAutoLevel;
        this.staleMinutes = staleMinutes;
        this.graceMinutes = graceMinutes;
        this.challengeTtlSeconds = challengeTtlSeconds;
    }

    // ------------------------------------------------------------------
    // 只读接口
    // ------------------------------------------------------------------

    /** 分页查询修复计划（旧签名，等价于不带 stage / 登录人身份）。 */
    public CommonResult<CommonPage<Map<String, Object>>> listRepairPlans(
            Integer status, String incidentNo, String domain, String keyword, String riskLevel,
            Integer pageNum, Integer pageSize) {
        return listRepairPlans(status, incidentNo, domain, keyword, riskLevel,
                null, null, false, false, pageNum, pageSize);
    }

    /** 分页查询修复计划，可按状态、事件编号、业务域、关键字、风险档位与状态页签 stage 筛选。 */
    public CommonResult<CommonPage<Map<String, Object>>> listRepairPlans(
            Integer status, String incidentNo, String domain, String keyword, String riskLevel,
            String stage, String viewer, boolean canApprove, boolean canExecute,
            Integer pageNum, Integer pageSize) {
        PlanFilterValues fv = parseFilterValues(domain, keyword, riskLevel);
        if (fv.error() != null) {
            return CommonResult.failed(fv.error());
        }
        String normalizedStage = stage;
        if (normalizedStage != null) {
            normalizedStage = normalizedStage.trim();
            if (normalizedStage.isEmpty()) {
                normalizedStage = null;
            } else if (!STAGES.contains(normalizedStage)) {
                return CommonResult.failed(STAGE_INVALID);
            }
        }
        try {
            Long total;
            List<Map<String, Object>> rows;
            try (Connection c = dataSource.getConnection()) {
                total = repository.countRepairPlans(c, status, incidentNo, fv.domain(), fv.keyword(),
                        fv.riskLevel(), normalizedStage, viewer, canApprove, canExecute);
                rows = repository.listRepairPlans(c, status, incidentNo, fv.domain(), fv.keyword(),
                        fv.riskLevel(), normalizedStage, viewer, canApprove, canExecute,
                        pageSize, (pageNum - 1) * pageSize);
            }
            return CommonResult.success(page(pageNum, pageSize, total, rows));
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 修复计划面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 队列状态页签的全局计数：status_counts 全 11 状态补齐 + pending_human + pending_my_action + in_progress + finished。 */
    public CommonResult<Map<String, Object>> repairPlanSummary(
            String incidentNo, String domain, String keyword, String riskLevel,
            String viewer, boolean canApprove, boolean canExecute) {
        PlanFilterValues fv = parseFilterValues(domain, keyword, riskLevel);
        if (fv.error() != null) {
            return CommonResult.failed(fv.error());
        }
        try {
            List<Map<String, Object>> rows;
            try (Connection c = dataSource.getConnection()) {
                rows = repository.repairPlanStatusCounts(c, incidentNo, fv.domain(), fv.keyword(),
                        fv.riskLevel(), viewer);
            }
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (int i = 1; i <= 11; i++) {
                counts.put(String.valueOf(i), 0);
            }
            int total = 0;
            int pendingHuman = 0;
            int inProgress = 0;
            int finished = 0;
            int selfApprovedExecute = 0;
            int pendingExecute = 0;
            for (Map<String, Object> row : rows) {
                int st = number(row.get("status"));
                int cnt = number(row.get("cnt"));
                total += cnt;
                if (st >= 1 && st <= 11) {
                    counts.put(String.valueOf(st), cnt);
                }
                if (st == 3 || st == 4) pendingHuman += cnt;
                if (st == 5 || st == 6) inProgress += cnt;
                if (st >= 7 && st <= 11) finished += cnt;
                if (st == 4) {
                    pendingExecute += cnt;
                    selfApprovedExecute += number(row.get("approved_by_viewer"));
                }
            }
            int pendingMine = (canApprove ? counts.get("3") : 0)
                    + (canExecute ? Math.max(0, pendingExecute - selfApprovedExecute) : 0);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("total", total);
            data.put("status_counts", counts);
            data.put("pending_human", pendingHuman);
            data.put("pending_my_action", pendingMine);
            data.put("in_progress", inProgress);
            data.put("finished", finished);
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 修复计划面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 计划详情（旧签名，等价于未登录身份）。 */
    public CommonResult<Map<String, Object>> repairPlanDetail(long planId) {
        return repairPlanDetail(planId, null, false, false);
    }

    /** 计划详情：计划本体、前置条件、参数、中心上下文、诊断运行、下一步动作、创建节点与状态变更轨迹。 */
    public CommonResult<Map<String, Object>> repairPlanDetail(
            long planId, String viewer, boolean canApprove, boolean canExecute) {
        try {
            Map<String, Object> plan;
            Map<String, Object> center;
            try (Connection c = dataSource.getConnection()) {
                plan = repository.readPlanRow(c, planId);
                center = plan == null ? null : repository.readPlanCenterRow(c, planId);
            }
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
            String actionName = str(plan.get("action"));
            boolean approvalRequired = actionRegistry.approvalRequired(actionName);
            data.put("approval_required", approvalRequired);
            data.put("domain", center == null ? null : center.get("domain"));
            data.put("incident_title", center == null ? null : center.get("incident_title"));
            data.put("incident_severity", center == null ? null : center.get("incident_severity"));
            data.put("incident_status", center == null ? null : center.get("incident_status"));
            data.put("order_id", center == null ? null : center.get("order_id"));
            data.put("order_sn", center == null ? null : center.get("order_sn"));
            data.put("approved_at", center == null ? null : center.get("approved_at"));
            data.put("latest_execution_id", center == null ? null : center.get("latest_execution_id"));
            data.put("latest_execution_status", center == null ? null : center.get("latest_execution_status"));
            data.put("latest_execution_outcome_code",
                    center == null ? null : center.get("latest_execution_outcome_code"));
            data.put("latest_execution_finished_at",
                    center == null ? null : center.get("latest_execution_finished_at"));
            String digest = gateway.commandDigest(planId, str(plan.get("action")));
            data.put("command_digest", digest == null || digest.isEmpty()
                    ? null : digest.substring(0, Math.min(8, digest.length())));
            data.put("command_summary", commandSummary(plan));
            data.put("dry_run_supported", OpsRepairDryRunService.SUPPORTED.contains(str(plan.get("action"))));
            int planStatus = number(plan.get("status"));
            int planRisk = number(plan.get("risk_level"));
            Integer approvalEligible = plan.get("approval_eligible") == null
                    ? null : number(plan.get("approval_eligible"));
            String approvedBy = str(plan.get("approved_by"));
            try (Connection c = dataSource.getConnection()) {
                data.put("status_history", repository.planStatusHistory(c, planId));
                long incidentId = number(plan.get("incident_id"));
                Map<String, Object> run = incidentId > 0
                        ? repository.latestLinkedDiagnosisRun(c, incidentId, planId) : null;
                data.put("diagnosis_run", diagnosisRunView(run));
            }
            data.put("created", createdView(plan));
            data.put("next_step", nextStepView(planStatus, approvalRequired));
            data.put("actions", actionsView(planStatus, planRisk, approvalRequired, approvalEligible,
                    approvedBy, viewer, canApprove, canExecute));
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 修复计划面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 分页查询执行记录，可按计划和执行状态筛选。 */
    public CommonResult<CommonPage<Map<String, Object>>> listExecutions(
            Long planId, Integer status, Integer pageNum, Integer pageSize) {
        try {
            Long total;
            List<Map<String, Object>> rows;
            try (Connection c = dataSource.getConnection()) {
                total = repository.countExecutions(c, planId, status);
            }
            try (Connection c = dataSource.getConnection()) {
                rows = repository.listExecutions(c, planId, status, pageSize, (pageNum - 1) * pageSize);
            }
            return CommonResult.success(page(pageNum, pageSize, total, rows));
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 修复计划面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 执行记录详情，附带解析后的预检结果、前后状态和校验结果。 */
    public CommonResult<Map<String, Object>> executionDetail(long executionId) {
        try {
            Map<String, Object> row;
            try (Connection c = dataSource.getConnection()) {
                row = repository.executionRow(c, executionId);
            }
            if (row == null) {
                return CommonResult.failed(EXECUTION_NOT_FOUND);
            }
            Map<String, Object> data = new LinkedHashMap<>(row);
            data.put("precheck_result_parsed", parseJson(row.get("precheck_result")));
            data.put("verify_result_parsed",
                    OpsViewNormals.normalizeVerifyResult(parseJson(row.get("verify_result"))));
            data.put("before_state_parsed", parseJson(row.get("before_state")));
            data.put("after_state_parsed", parseJson(row.get("after_state")));
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 修复计划面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 分页查询审计轨迹，可按操作者、动作和时间范围筛选。 */
    public CommonResult<CommonPage<Map<String, Object>>> auditLogs(
            String actor, String action, String dateFrom, String dateTo, Integer pageNum, Integer pageSize) {
        try {
            Long total;
            List<Map<String, Object>> rows;
            try (Connection c = dataSource.getConnection()) {
                total = repository.countAuditLogs(c, actor, action, dateFrom, dateTo);
            }
            try (Connection c = dataSource.getConnection()) {
                rows = repository.listAuditLogs(c, actor, action, dateFrom, dateTo,
                        pageSize, (pageNum - 1) * pageSize);
            }
            return CommonResult.success(page(pageNum, pageSize, total, rows));
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 修复计划面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 回显风险档位、自动执行上限、超时阈值和动作注册表。 */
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
    // 写接口的业务逻辑（权限已由接口类校验）
    // ------------------------------------------------------------------

    /** 执行前预检：重读权威状态逐条核验，全部通过后按状态机推进并签发预检令牌。 */
    public CommonResult<Map<String, Object>> precheck(long planId, String requestId, String actor) {
        try {
            Map<String, Object> plan;
            try (Connection c = dataSource.getConnection()) {
                plan = repository.readPlanRow(c, planId);
            }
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
                Map<String, Object> t1;
                try (Connection c = dataSource.getConnection()) {
                    t1 = repository.transitionPlan(c, planId, 1, 2, actor, "预检通过：计划进入 PRECHECKED");
                }
                if (!"TRANSITIONED".equals(str(t1 == null ? null : t1.get("result_code")))) {
                    return conflict("OPS_PLAN_TRANSITION_FAILED", "1→2 迁移未成功：" + describe(t1));
                }
                status = 2;
                version = number(plan.get("version"));
            }
            if (status == 2 && actionRegistry.approvalRequired(action)) {
                Map<String, Object> t2;
                try (Connection c = dataSource.getConnection()) {
                    t2 = repository.transitionPlan(c, planId, 2, 3, actor, "预检通过：提交审批（发资格位）");
                }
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
            LOGGER.info("precheck 通过（plan_id={}，actor={}，version={}，request_id={}）",
                    planId, actor, version, requestId);
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("PRECHECK_FAILED（详见服务端日志）", e);
            return CommonResult.failed("PRECHECK_FAILED");
        }
    }

    /** 签发一次性审批挑战令牌，绑定登录者、计划版本和命令摘要。 */
    public CommonResult<Map<String, Object>> approvalChallenge(long planId, String subject) {
        try {
            Map<String, Object> plan;
            try (Connection c = dataSource.getConnection()) {
                plan = repository.readPlanRow(c, planId);
            }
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

            Map<String, Object> summary = commandSummary(plan);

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
    public CommonResult<Map<String, Object>> approve(long planId, String idempotencyKey,
                                                     Map<String, Object> body, String approver) {
        try {
            Map<String, Object> plan;
            try (Connection c = dataSource.getConnection()) {
                plan = repository.readPlanRow(c, planId);
            }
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
            Map<String, Object> result;
            try (Connection c = dataSource.getConnection()) {
                result = repository.approvePlan(c, planId, version, approver,
                        gateway.schemaVersionOf(str(plan.get("action"))));
            }
            String rc = result == null ? null : str(result.get("result_code"));
            if ("APPROVED".equals(rc)) {
                LOGGER.info("approve 成功（plan_id={}，approver={}，idempotency_key={}）",
                        planId, approver, idempotencyKey);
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
    public CommonResult<Map<String, Object>> reject(long planId, String idempotencyKey,
                                                    Map<String, Object> body, String actor) {
        String reason = body == null ? null : str(body.get("reason"));
        if (reason == null || reason.isBlank()) {
            return new CodeResult<>(400L, "OPS_REJECT_REASON_REQUIRED: 驳回理由必填", null);
        }
        try {
            Map<String, Object> plan;
            try (Connection c = dataSource.getConnection()) {
                plan = repository.readPlanRow(c, planId);
            }
            if (plan == null) {
                return CommonResult.failed(PLAN_NOT_FOUND);
            }
            Map<String, Object> result;
            try (Connection c = dataSource.getConnection()) {
                result = repository.transitionPlan(c, planId, 3, 11, actor, reason);
            }
            String rc = result == null ? null : str(result.get("result_code"));
            if ("TRANSITIONED".equals(rc)) {
                LOGGER.info("reject 成功（plan_id={}，actor={}，idempotency_key={}）",
                        planId, actor, idempotencyKey);
                return CommonResult.success(result);
            }
            return new CodeResult<>(409L, rc == null ? "OPS_REJECT_FAILED" : rc, result);
        } catch (SQLException e) {
            LOGGER.error("REJECT_FAILED（详见服务端日志）", e);
            return CommonResult.failed("REJECT_FAILED");
        }
    }

    /** 受理执行：委托网关；返回 202 只表示已受理，不代表修复成功。 */
    public ResponseEntity<CommonResult<Map<String, Object>>> execute(
            long planId, int expectedVersion, Map<String, Object> body,
            String actor, String idempotencyKey, String requestId) {
        String precheckId = body == null ? null : str(body.get("precheck_id"));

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
                ? ResponseEntity.status(HttpStatus.ACCEPTED)
                .header("Location", "/ops/executions/" + outcome.executionId)
                : ResponseEntity.ok();
        return builder.body(new CodeResult<>(outcome.code, outcome.resultCode, data));
    }

    // ------------------------------------------------------------------
    // P1-1 人工建计划：admin 代理 mall-ai 起草服务
    // ------------------------------------------------------------------

    /** 人工选动作建计划；本类只代理，计划写入仍在 mall-ai（admin 对 plan 无 INSERT）。 */
    public ResponseEntity<Map<String, Object>> createManualPlan(String incidentNo, String idempotencyKey,
                                                                Map<String, Object> body, String actor) {
        return proxyManualPlan(() -> aiOpsClient.draftPlan(actor, incidentNo, idempotencyKey, body));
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

    /**
     * 把审批说明追加成一条审计记录（{@code action=NOTE}，{@code detail.about=APPROVE}）。
     *
     * <p>批准过程没有 comment 入参，detail 里只有计划、版本、审批人和摘要；要把说明并入批准记录
     * 就得修改存储过程，因此改为在批准成功后再追加一条独立记录。审计表只增不改，action 的取值
     * 也在既有枚举范围内。
     *
     * <p>失败语义：此时批准已经生效，审批说明写入失败只记录告警，不回滚批准，也不把成功响应改成 500。
     */
    private void persistApprovalComment(long planId, int version, Map<String, Object> plan,
                                        String approver, String comment) {
        if (comment == null || comment.isBlank()) {
            return;
        }
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("plan_id", planId);
            detail.put("version", version);
            detail.put("approver", approver);
            detail.put("comment", comment);
            detail.put("about", "APPROVE");
            repository.insertApprovalComment(c, number(plan.get("incident_id")), approver,
                    JSONUtil.toJsonStr(detail),
                    "plan:" + planId + ":APPROVE_COMMENT:" + approver + ":v" + version);
        } catch (SQLException e) {
            LOGGER.warn("审批说明落审计失败（批准已生效，不回滚；plan_id={}，approver={}）：{}",
                    planId, approver, e.getMessage());
        }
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

    private record PlanFilterValues(String domain, String keyword, Integer riskLevel, IErrorCode error) {
    }

    /** 列表与 summary 共用同一套 domain/keyword/riskLevel 校验与归一（非法值在开库前返回固定 400）。 */
    private static PlanFilterValues parseFilterValues(String domain, String keyword, String riskLevel) {
        String normalizedDomain = domain;
        if (normalizedDomain != null) {
            normalizedDomain = normalizedDomain.trim();
            if (normalizedDomain.isEmpty() || normalizedDomain.length() != 1
                    || "ABCDE".indexOf(normalizedDomain.charAt(0)) < 0) {
                return new PlanFilterValues(null, null, null, DOMAIN_INVALID);
            }
        }
        String normalizedKeyword = keyword;
        if (normalizedKeyword != null) {
            normalizedKeyword = normalizedKeyword.trim();
            if (normalizedKeyword.isEmpty()) {
                normalizedKeyword = null;
            } else if (normalizedKeyword.length() > 64) {
                return new PlanFilterValues(null, null, null, KEYWORD_INVALID);
            }
        }
        Integer parsedRiskLevel = null;
        if (riskLevel != null) {
            String raw = riskLevel.trim();
            if (raw.isEmpty()) {
                return new PlanFilterValues(null, null, null, RISK_LEVEL_INVALID);
            }
            try {
                parsedRiskLevel = Integer.valueOf(raw);
            } catch (NumberFormatException e) {
                return new PlanFilterValues(null, null, null, RISK_LEVEL_INVALID);
            }
            if (parsedRiskLevel < 0 || parsedRiskLevel > 3) {
                return new PlanFilterValues(null, null, null, RISK_LEVEL_INVALID);
            }
        }
        return new PlanFilterValues(normalizedDomain, normalizedKeyword, parsedRiskLevel, null);
    }

    private static String planStatusLabel(Integer status) {
        if (status == null) return "状态未回传";
        return PLAN_STATUS_LABELS.getOrDefault(status, "状态未回传");
    }

    private static String runStatusLabel(Integer status) {
        if (status == null) return null;
        return RUN_STATUS_LABELS.getOrDefault(status, "状态未知");
    }

    /** 详情关联诊断运行：无来源（工作流计划或无 repair_plan_created 事件）返回 null，不编造。 */
    private static Map<String, Object> diagnosisRunView(Map<String, Object> row) {
        if (row == null) return null;
        Integer status = row.get("status") == null ? null : number(row.get("status"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", row.get("run_id"));
        out.put("status", status);
        out.put("status_label", runStatusLabel(status));
        out.put("create_time", row.get("create_time"));
        return out;
    }

    /** 创建节点：来自计划行本身（不补假审计行；status_history 形状保持不变）。 */
    private static Map<String, Object> createdView(Map<String, Object> plan) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created_by", plan.get("created_by"));
        out.put("create_time", plan.get("create_time"));
        out.put("initial_status", 1);
        out.put("initial_status_label", planStatusLabel(1));
        return out;
    }

    private static Map<String, Object> nextStepView(int status, boolean approvalRequired) {
        Map<String, Object> out = new LinkedHashMap<>();
        switch (status) {
            case 1 -> putStep(out, "PRECHECK", "待前置核验", "通过前置核验后才会进入审批或执行。");
            case 2 -> {
                if (approvalRequired) {
                    putStep(out, "SUBMIT_APPROVAL", "已预检，待进入审批", "需审批动作请完成前置核验并提交审批。");
                } else {
                    putStep(out, "EXECUTE", "已预检，待执行", "执行前请重新完成前置核验，取得预检令牌后再提交执行。");
                }
            }
            case 3 -> putStep(out, "APPROVE", "待你核对后批准", "核对命令摘要后批准，或填写理由驳回。");
            case 4 -> putStep(out, "EXECUTE", "已批准，待执行", "执行前请重新完成前置核验，取得预检令牌后再提交执行。");
            case 5, 6 -> putStep(out, "WAIT_EXECUTION", "执行中，等待结果", "已受理不代表成功，终态以执行记录与验证结论为准。");
            case 7 -> putStep(out, "DONE", "已完成", "查看操作记录与执行结果。");
            case 8 -> putStep(out, "FAILED", "执行失败", "请查看执行记录与验证结论后人工处理。");
            case 9 -> putStep(out, "ESCALATED", "已升级，待人工处理", "计划已升级，需人工介入处理。");
            case 10 -> putStep(out, "STALE", "计划已失效", "命令内容已变化，需重新起草并重走审批。");
            case 11 -> putStep(out, "REJECTED", "已驳回", "计划已驳回，未执行。");
            default -> putStep(out, "UNKNOWN", "状态未回传", "请重新读取计划状态。");
        }
        return out;
    }

    private static void putStep(Map<String, Object> out, String code, String label, String hint) {
        out.put("code", code);
        out.put("label", label);
        out.put("hint", hint);
    }

    /**
     * 下一步可发起动作：enabled 只表状态层与身份层是否允许发起；审批回执与预检令牌属于本页会话内前置，
     * 由前端本地门控（prerequisite 指明依赖）。全部不可点原因都是中文。
     */
    private static List<Map<String, Object>> actionsView(int status, int riskLevel, boolean approvalRequired,
                                                         Integer approvalEligible, String approvedBy,
                                                         String viewer, boolean canApprove, boolean canExecute) {
        boolean loggedIn = viewer != null && !viewer.trim().isEmpty();
        String viewerName = loggedIn ? viewer.trim() : null;
        List<Map<String, Object>> actions = new ArrayList<>();

        boolean precheckOk = false;
        String precheckReason = null;
        if (!loggedIn) {
            precheckReason = "未登录后台账号";
        } else if (!canApprove) {
            precheckReason = "当前账号无审批权限";
        } else if (riskLevel >= 3) {
            precheckReason = "L3 风险动作不经网关执行";
        } else if (status < 1 || status > 4) {
            precheckReason = "当前状态不接受前置核验";
        } else {
            precheckOk = true;
        }
        actions.add(action("precheck", "前置核验", precheckOk, precheckReason, null));

        boolean challengeOk = false;
        String challengeReason = null;
        if (!loggedIn) {
            challengeReason = "未登录后台账号";
        } else if (!canApprove) {
            challengeReason = "当前账号无审批权限";
        } else if (status != 3) {
            challengeReason = "当前不在待审批状态";
        } else {
            challengeOk = true;
        }
        actions.add(action("approval_challenge", "领取审批回执", challengeOk, challengeReason, null));

        boolean approveOk = false;
        String approveReason = null;
        if (!loggedIn) {
            approveReason = "未登录后台账号";
        } else if (!canApprove) {
            approveReason = "当前账号无审批权限";
        } else if (status != 3) {
            approveReason = "当前不在待审批状态";
        } else if (approvalEligible == null || approvalEligible != 1) {
            approveReason = "审批资格未生效（approval_eligible=0）";
        } else {
            approveOk = true;
        }
        actions.add(action("approve", "批准", approveOk, approveReason, "approval_challenge"));

        boolean rejectOk = false;
        String rejectReason = null;
        if (!loggedIn) {
            rejectReason = "未登录后台账号";
        } else if (!canApprove) {
            rejectReason = "当前账号无审批权限";
        } else if (status != 3) {
            rejectReason = "当前不在待审批状态";
        } else {
            rejectOk = true;
        }
        actions.add(action("reject", "驳回", rejectOk, rejectReason, "approval_challenge"));

        boolean executeOk = false;
        String executeReason = null;
        if (!loggedIn) {
            executeReason = "未登录后台账号";
        } else if (!canExecute) {
            executeReason = "当前账号无执行权限";
        } else if (riskLevel >= 3) {
            executeReason = "L3 风险动作不经网关执行";
        } else {
            boolean stateOk = status == 4 || (status == 2 && riskLevel == 1 && !approvalRequired);
            if (!stateOk) {
                executeReason = status == 3 || status == 2 ? "尚未批准，不能执行" : "当前状态不接受执行";
            } else if (status == 4 && viewerName != null && viewerName.equals(approvedBy)) {
                executeReason = "执行人不能与审批人相同（需另一名具备执行权限的人执行）";
            } else {
                executeOk = true;
            }
        }
        actions.add(action("execute", "执行", executeOk, executeReason, "precheck"));
        return actions;
    }

    private static Map<String, Object> action(String code, String label, boolean enabled,
                                              String reason, String prerequisite) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", code);
        out.put("label", label);
        out.put("enabled", enabled);
        out.put("reason", enabled ? null : reason);
        out.put("prerequisite", prerequisite);
        return out;
    }

    /** 审批挑战与详情共用的只读命令摘要，确保两处字段形状同源。 */
    private static Map<String, Object> commandSummary(Map<String, Object> plan) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("action", plan.get("action"));
        summary.put("order_id", plan.get("order_id_raw"));
        summary.put("order_sn", plan.get("order_sn_raw"));
        summary.put("amount", plan.get("amount_raw"));
        summary.put("currency", plan.get("currency_raw"));
        summary.put("preconditions", parseJsonList(plan.get("preconditions")));
        return summary;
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

    /** 把存储过程返回整理成“结果码｜原因”，用于冲突响应。 */
    private static String describe(Map<String, Object> result) {
        if (result == null) {
            return "无结果集";
        }
        return str(result.get("result_code")) + "｜" + str(result.get("reason"));
    }

    /** 构造 409 冲突响应，body 中带机器可读的 result_code。 */
    public static CommonResult<Map<String, Object>> conflict(String code, String message) {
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
