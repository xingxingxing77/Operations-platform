package com.dev.mall.admin.ops.repair;

import cn.dev33.satoken.stp.StpUtil;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.admin.ops.common.OpsPermissionChecker;
import com.dev.mall.admin.ops.repair.OpsRepairPlanService;
import com.dev.mall.admin.ops.common.OpsViewNormals;
import com.dev.mall.admin.auth.service.UmsAdminService;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MallOps 修复计划与审批接口（F-P3-6 拆三层后的接口层）。
 *
 * <p>提供修复计划的列表与详情、预检、审批挑战、批准、驳回、执行受理、人工建计划代理，
 * 以及执行记录、审计轨迹和策略回显，共 12 个端点。整类由 {@code mall.ops.enabled=true} 控制：
 * 开关关闭时路由不注册，请求按 404 处理。
 *
 * <p>本类只做三件事：取登录人、查运营权限、把请求转交给 {@link OpsRepairPlanService}。
 * 业务逻辑在业务类，SQL 在 {@code OpsRepairPlanRepository}；写接口的 401/403 分支留在本类，
 * 执行口的 {@code If-Match} 解析与缺头 409 也留在本类（进业务类之前返回）。操作者身份只从
 * 登录态取（Sa-Token，经 {@link UmsAdminService#getCurrentUserDto()}），请求体自报的身份字段一律忽略；
 * 客户端传来的 {@code confirmed:true} 也不构成任何通过条件。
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

    private final UmsAdminService umsAdminService;
    private final OpsRepairPlanService planService;

    public OpsRepairPlanController(UmsAdminService umsAdminService, OpsRepairPlanService planService) {
        this.umsAdminService = umsAdminService;
        this.planService = planService;
    }

    // ------------------------------------------------------------------
    // 只读接口
    // ------------------------------------------------------------------

    /** 分页查询修复计划，可按状态、事件编号、业务域、关键字、风险档位与状态页签筛选；只读接口，不校验运营权限。 */
    @Operation(summary = "修复计划列表（筛选 + 状态页签 stage + 分页）")
    @RequestMapping(value = "/repair-plans", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<Map<String, Object>>> listRepairPlans(
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "incidentNo", required = false) String incidentNo,
            @RequestParam(value = "domain", required = false) String domain,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "riskLevel", required = false) String riskLevel,
            @RequestParam(value = "stage", required = false) String stage,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "20") Integer pageSize) {
        UserDto viewer = readViewer();
        return planService.listRepairPlans(status, incidentNo, domain, keyword, riskLevel, stage,
                viewerName(viewer),
                OpsPermissionChecker.granted(viewer, OpsPermissionChecker.Kind.APPROVE),
                OpsPermissionChecker.granted(viewer, OpsPermissionChecker.Kind.EXECUTE),
                pageNum, pageSize);
    }

    /** 队列状态页签的全局计数（不按当前页）；pending_my_action 按当前登录人职责分离计算。 */
    @Operation(summary = "修复计划队列状态计数（全局，不按当前页）")
    @RequestMapping(value = "/repair-plans/summary", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> repairPlanSummary(
            @RequestParam(value = "incidentNo", required = false) String incidentNo,
            @RequestParam(value = "domain", required = false) String domain,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "riskLevel", required = false) String riskLevel) {
        UserDto viewer = readViewer();
        return planService.repairPlanSummary(incidentNo, domain, keyword, riskLevel,
                viewerName(viewer),
                OpsPermissionChecker.granted(viewer, OpsPermissionChecker.Kind.APPROVE),
                OpsPermissionChecker.granted(viewer, OpsPermissionChecker.Kind.EXECUTE));
    }

    /** 计划详情：计划本体、前置条件、参数、诊断运行、下一步动作与状态变更轨迹。 */
    @Operation(summary = "修复计划详情（前置条件逐条 + 参数 + 下一步动作 + 状态机轨迹）")
    @RequestMapping(value = "/repair-plans/{planId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> repairPlanDetail(@PathVariable("planId") long planId) {
        UserDto viewer = readViewer();
        return planService.repairPlanDetail(planId, viewerName(viewer),
                OpsPermissionChecker.granted(viewer, OpsPermissionChecker.Kind.APPROVE),
                OpsPermissionChecker.granted(viewer, OpsPermissionChecker.Kind.EXECUTE));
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
        return planService.listExecutions(planId, status, pageNum, pageSize);
    }

    /** 执行记录详情，附带解析后的预检结果、前后状态和校验结果。 */
    @Operation(summary = "执行记录详情（precheck 逐条读数 + before/after + verify_result）")
    @RequestMapping(value = "/executions/{executionId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> executionDetail(@PathVariable("executionId") long executionId) {
        return planService.executionDetail(executionId);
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
        return planService.auditLogs(actor, action, dateFrom, dateTo, pageNum, pageSize);
    }

    /** 回显风险档位、自动执行上限、超时阈值和动作注册表。 */
    @Operation(summary = "MallOps 策略回显（L0-L3 档位 + 阈值 + 动作注册表）")
    @RequestMapping(value = "/policy", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> policy() {
        return planService.policy();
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
        return planService.precheck(planId, requestId, user.getUsername());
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
        return planService.approvalChallenge(planId, user.getUsername());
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
        return planService.approve(planId, idempotencyKey, body, user.getUsername());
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
        return planService.reject(planId, idempotencyKey, body, user.getUsername());
    }

    /** 受理执行：校验权限与 If-Match 后委托给业务层；返回 202 只表示已受理，不代表修复成功。 */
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
            return ResponseEntity.ok(OpsRepairPlanService.conflict(
                    "OPS_IF_MATCH_REQUIRED", "execute 必带 If-Match: <plan.version>"));
        }
        return planService.execute(planId, expectedVersion, body,
                user.getUsername(), idempotencyKey, requestId);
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
        return planService.createManualPlan(incidentNo, idempotencyKey, body, actor);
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
    public static Object normalizeVerifyResult(Object parsed) {
        return OpsViewNormals.normalizeVerifyResult(parsed);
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

    private UserDto currentUser() {
        return umsAdminService.getCurrentUserDto();
    }

    /** 只读口的登录人：未登录/会话不完整一律按匿名处理，不把读接口变成必须登录。 */
    private UserDto readViewer() {
        try {
            return umsAdminService.getCurrentUserDto();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String viewerName(UserDto viewer) {
        return viewer == null ? null : viewer.getUsername();
    }

    private Map<String, Object> opsDenied(int code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", message);
        m.put("data", null);
        return m;
    }
}
