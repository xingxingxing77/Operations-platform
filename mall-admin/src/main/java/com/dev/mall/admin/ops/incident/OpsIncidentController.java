package com.dev.mall.admin.ops.incident;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.admin.ops.common.OpsPermissionChecker;
import com.dev.mall.admin.ops.incident.OpsIncidentService;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;
import java.util.Map;

/**
 * 异常事件接口：列表、详情、证据、诊断、审计五个只读入口，加上人工报障、处理备注、指派、关单、标记误报、定向调查六个写入入口。
 *
 * <p>F-P3-4 起本类只做三件事：取登录人、查 EXECUTE 资源位、把请求转交
 * {@link OpsIncidentService}。事务编排、报障归并/重试、备注与关单的幂等、五个读口的查询编排都在
 * 业务类；全部 SQL 在 {@code OpsIncidentRepository}。既有方法签名、参数与返回形状与拆分前一致；
 * E-P2 按方案新增负责人指派入口。
 *
 * <p>整个控制器受配置开关 {@code mall.ops.enabled} 控制：开关关闭时不注册任何路由，请求返回 404。
 */
@Controller
@Hidden
@Tag(name = "OpsIncidentController", description = "MallOps 异常事件接口")
@RequestMapping("/ops/incidents")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsIncidentController {

    private final UmsAdminService umsAdminService;
    private final OpsIncidentService incidentService;

    public OpsIncidentController(UmsAdminService umsAdminService, OpsIncidentService incidentService) {
        this.umsAdminService = umsAdminService;
        this.incidentService = incidentService;
    }

    /** 事件列表：按状态、严重度、类型、业务域、关键字筛选并分页；pageSize 上限 100 由全局参数校验统一拦截。 */
    @Operation(summary = "异常事件列表（筛选 + 分页）")
    @RequestMapping(value = "", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> list(
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "severity", required = false) Integer severity,
            @RequestParam(value = "type", required = false) String type,
            @RequestParam(value = "domain", required = false) String domain,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "20") Integer pageSize) {
        return incidentService.list(status, severity, type, domain, keyword, pageNum, pageSize);
    }

    /** 人工报障：请求体三键 order_sn / title / description，写入一条 source=2 的事件。 */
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
        Long adminId = opsUser.getId();
        if (adminId == null) {
            // 会话里有用户对象却缺 id：按未登录处理，避免写出 admin:null
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        return incidentService.report(body, actor(adminId));
    }

    /** 处理备注：请求体只有 note，写入一条 action=NOTE 的审计记录，不改动业务表。 */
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
        Long adminId = opsUser.getId();
        if (adminId == null) {
            // 会话里有用户对象却缺 id：按未登录处理，避免写出 admin:null
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        return incidentService.note(incidentNo, body, actor(adminId));
    }

    /** 指派事件负责人：请求体 owner_admin_id 为整数或 null（null 取消指派），写审计 action=ASSIGN。 */
    @Operation(summary = "事件负责人指派（同值 no-op；同 transition 重放审计幂等）")
    @RequestMapping(value = "/{incidentNo}/assign", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> assign(@PathVariable("incidentNo") String incidentNo,
                                                    @RequestBody(required = false) Map<String, Object> body) {
        // 与 notes/close 同档：登录后台账号 + EXECUTE 资源位，失败关闭；actor 只从会话取，⛔ 采信请求体自报身份
        UserDto opsUser = umsAdminService.getCurrentUserDto();
        if (opsUser == null) {
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!OpsPermissionChecker.granted(opsUser, OpsPermissionChecker.Kind.EXECUTE)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, OpsPermissionChecker.denyMessage());
        }
        Long adminId = opsUser.getId();
        if (adminId == null) {
            // 会话里有用户对象却缺 id：按未登录处理，避免写出 admin:null
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        return incidentService.assign(incidentNo, body, actor(adminId));
    }

    /** 关单：请求体只有 reason，目标状态固定为 6 CLOSED，合法来源只有 4 RESOLVED 与 7 FALSE_POSITIVE。 */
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
        Long adminId = opsUser.getId();
        if (adminId == null) {
            // 会话里有用户对象却缺 id：按未登录处理，避免写出 admin:null
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        return incidentService.close(incidentNo, body, actor(adminId));
    }

    /**
     * 标记误报：请求体 {@code {reason_code, note}}，仅活动态 → 7 FALSE_POSITIVE，写 action=FALSE_POSITIVE 审计，
     * 不可撤销（AG-P1 人工治理，细则见 09 §3）。
     */
    @Operation(summary = "标记误报（仅活动态 ⇒ FALSE_POSITIVE，终态不可撤销）")
    @RequestMapping(value = "/{incidentNo}/false-positive", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> falsePositive(@PathVariable("incidentNo") String incidentNo,
                                                           @RequestBody(required = false) Map<String, Object> body) {
        // 与 notes/close 同档：登录后台账号 + EXECUTE 资源位，失败关闭；actor 只从会话取，⛔ 采信请求体自报身份
        UserDto opsUser = umsAdminService.getCurrentUserDto();
        if (opsUser == null) {
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!OpsPermissionChecker.granted(opsUser, OpsPermissionChecker.Kind.EXECUTE)) {
            return CommonResult.failed(ResultCode.FORBIDDEN, OpsPermissionChecker.denyMessage());
        }
        Long adminId = opsUser.getId();
        if (adminId == null) {
            // 会话里有用户对象却缺 id：按未登录处理，避免写出 admin:null
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        return incidentService.markFalsePositive(incidentNo, body, actor(adminId));
    }

    /**
     * 定向调查：请求体 {@code {domain:"A".."E"}}，只对指定业务域发起单域调查员补查。
     * 返回 202 表示已受理（run 已排队，不代表已完成）；同一事件有进行中诊断/调查运行时返回 409 冲突。
     */
    @Operation(summary = "定向调查（只跑指定业务域调查员；202=受理≠完成）")
    @RequestMapping(value = "/{incidentNo}/investigate", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<CommonResult<Map<String, Object>>> investigate(
            @PathVariable("incidentNo") String incidentNo,
            @RequestBody(required = false) Map<String, Object> body) {
        UserDto opsUser = umsAdminService.getCurrentUserDto();
        if (opsUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态"));
        }
        if (!OpsPermissionChecker.granted(opsUser, OpsPermissionChecker.Kind.EXECUTE)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(CommonResult.failed(ResultCode.FORBIDDEN, OpsPermissionChecker.denyMessage()));
        }
        Long adminId = opsUser.getId();
        if (adminId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态"));
        }
        return incidentService.investigate(incidentNo, body, actor(adminId));
    }

    /** 事件详情：事件本身，加上最新一版修复计划和最新一次诊断的摘要。 */
    @Operation(summary = "异常事件详情（主卡 + 最新计划/诊断摘要）")
    @RequestMapping(value = "/{incidentNo}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> detail(@PathVariable("incidentNo") String incidentNo) {
        return incidentService.detail(incidentNo);
    }

    /** 证据列表，payload 全量返回。 */
    @Operation(summary = "事件证据列表")
    @RequestMapping(value = "/{incidentNo}/evidence", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> evidence(@PathVariable("incidentNo") String incidentNo) {
        return incidentService.evidence(incidentNo);
    }

    /** 诊断运行列表。 */
    @Operation(summary = "事件诊断运行列表")
    @RequestMapping(value = "/{incidentNo}/diagnoses", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> diagnoses(@PathVariable("incidentNo") String incidentNo) {
        return incidentService.diagnoses(incidentNo);
    }

    /** 审计轨迹（只增不改的 ops_audit_event 记录流）。 */
    @Operation(summary = "事件审计轨迹")
    @RequestMapping(value = "/{incidentNo}/audit", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> audit(@PathVariable("incidentNo") String incidentNo) {
        return incidentService.audit(incidentNo);
    }

    /**
     * 把 source_type（1 DB_SNAPSHOT / 2 EXTERNAL_API / 3 RAG / 4 AUDIT）转成稳定的 kind 名称；
     * 未登记的值返回 null。业务类在证据整形时调用本方法（与 F-P3-1/F-P3-3 的静态纯函数同口径）。
     */
    public static String kindOf(Object sourceType) {
        return OpsViewNormals.kindOf(sourceType);
    }

    /** 审计 actor 的统一拼法：只从接口类拿到的登录用户 id 生成，不读请求体。 */
    private static String actor(long adminId) {
        return "admin:" + adminId;
    }
}
