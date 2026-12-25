package com.dev.mall.admin.ops.diagnosis;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.admin.ops.common.OpsPermissionChecker;
import com.dev.mall.admin.ops.diagnosis.OpsDiagnosisService;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;
import java.util.Map;

/**
 * MallOps 诊断的触发入口与多 Agent 运行视图。
 *
 * <p>F-P3-3 起本类只做三件事：取登录人、查 EXECUTE 资源位、把请求转交
 * {@link OpsDiagnosisService}。事务编排、建 run、审计、取消结果码映射、签票与四个读时视图
 * 都在业务类；全部 SQL 在 {@code OpsDiagnosisRepository}。类名、网址、方法签名、参数与
 * 返回形状与拆分前一致。
 *
 * <p>对外九个接口：创建运行（202 表示已受理，不代表已完成；同一故障事件同时只允许一个活动运行，
 * 重复或并发请求返回已存在的那次运行）、全局运行列表、运行详情、运行事件时间线、各 Agent 状态、
 * 任务委派消息（时间线、各 Agent 状态与消息在读取时从 ops_diagnosis_event 事件流拼装）、运行导出、
 * 取消运行、签发诊断 SSE 用的短期票。⛔ 不提供 DELETE /ops/diagnoses/{runId}（诊断运行属审计证据）。
 *
 * <p>整个类由配置开关 mall.ops.enabled 控制：开关关闭时该路由不注册，访问得到 404。
 */
@Controller
@Hidden
@Tag(name = "OpsDiagnosisController", description = "MallOps 诊断触发与多 Agent 运行视图")
@RequestMapping("/ops")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsDiagnosisController {

    private final UmsAdminService umsAdminService;
    private final OpsDiagnosisService diagnosisService;

    public OpsDiagnosisController(UmsAdminService umsAdminService, OpsDiagnosisService diagnosisService) {
        this.umsAdminService = umsAdminService;
        this.diagnosisService = diagnosisService;
    }

    // ------------------------------------------------------------------ 创建运行（POST）

    /**
     * 触发诊断：返回 202 表示已受理，运行状态为 QUEUED。同一故障事件只允许一个活动运行，
     * 重复或并发请求返回已有的 run_id。
     */
    @Operation(summary = "触发诊断（建 run；202=受理≠完成）")
    @RequestMapping(value = "/incidents/{incidentNo}/diagnose", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<CommonResult<Map<String, Object>>> diagnose(
            @PathVariable("incidentNo") String incidentNo) {
        // 🔴 MO-Fix-K：同 repair-plan 家族的资源位校验（真 HTTP 档位，与 OpsHttpStatusAdvice 口径一致）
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
            // 会话里有用户对象却缺 id：按未登录处理，避免写出 admin:null 或在拆箱时 NPE
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态"));
        }
        return diagnosisService.diagnose(incidentNo, actor(adminId));
    }

    // ------------------------------------------------------------------ 查询接口（GET）

    /**
     * 全局运行列表（跨事件），供诊断工作台左侧列表使用：可按运行状态（状态名或存储值）与事件号精确筛选，
     * 按 create_time DESC, id DESC 分页；空结果返回空页。pageSize 上界由 RequestParamGuardInterceptor 统一拦截。
     */
    @Operation(summary = "全局诊断运行列表（跨事件筛选 + 分页）")
    @RequestMapping(value = "/diagnoses", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<Map<String, Object>>> listRuns(
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "incidentNo", required = false) String incidentNo,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "20") Integer pageSize) {
        return diagnosisService.listRuns(status, incidentNo, pageNum, pageSize);
    }

    /** 运行详情，供轮询使用：返回状态、假设、缺失证据、诊断结论、步骤轨迹，以及从事件流即时拼装的 Agent 概要。 */
    @Operation(summary = "诊断运行详情（轮询兜底）")
    @RequestMapping(value = "/diagnoses/{runId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> detail(@PathVariable("runId") Long runId) {
        return diagnosisService.detail(runId);
    }

    /**
     * 运行事件时间线只读口：按 seq 游标增量读取普通诊断事件（event_class=1），ts 取事件原始 create_time。
     * 这不是 SSE 流（不要求一次性票），只是普通后台读口；run 不存在回 404 OPS_RUN_NOT_FOUND。
     */
    @Operation(summary = "运行事件时间线（只读；seq 游标增量）")
    @RequestMapping(value = "/diagnoses/{runId}/events", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> events(
            @PathVariable("runId") Long runId,
            @RequestParam(value = "sinceSeq", required = false, defaultValue = "0") Long sinceSeq,
            @RequestParam(value = "limit", required = false, defaultValue = "200") Integer limit) {
        return diagnosisService.events(runId, sinceSeq, limit);
    }

    /** 各 Agent 的状态视图：读取时由 agent.started、agent.handoff、tool.completed、evidence.added、agent.completed、agent.failed 六类事件拼装。 */
    @Operation(summary = "Agent 运行视图（读时组装）")
    @RequestMapping(value = "/diagnoses/{runId}/agents", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> agents(@PathVariable("runId") Long runId) {
        return diagnosisService.agents(runId);
    }

    /**
     * 任务委派与结果回传消息：读取时从事件流拼装，agent.handoff 事件转成 dispatch 类型，
     * agent.message 按原内容返回。分页在内存中完成，页码越界时返回空页而不是报错。
     */
    @Operation(summary = "任务委派与结果回传（读时组装 + 分页）")
    @RequestMapping(value = "/diagnoses/{runId}/messages", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<Map<String, Object>>> messages(
            @PathVariable("runId") Long runId,
            @RequestParam(value = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", required = false, defaultValue = "20") Integer pageSize) {
        return diagnosisService.messages(runId, pageNum, pageSize);
    }

    /**
     * 运行导出（只读脱敏 JSON 包）：后台登录态，与运行详情同守卫；复用详情/Agent/消息/事件组装函数。
     * ⛔ 不提供 DELETE /ops/diagnoses/{runId}（诊断运行属审计证据，保留期由运维数据保留策略处理）。
     */
    @Operation(summary = "运行导出（脱敏 JSON 包；只读）")
    @RequestMapping(value = "/diagnoses/{runId}/export", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> export(@PathVariable("runId") Long runId) {
        return diagnosisService.export(runId);
    }

    // ------------------------------------------------------------------ 取消运行（POST）

    /**
     * 协作式取消：只调用受限存储过程 {@code ops_request_cancel(p_run_id, p_actor)}，不直接 UPDATE 运行状态，
     * 因为运行状态不在应用账号的列级更新权限内。
     *
     * <p>过程结果码与响应一一对应：NO_SUCH_RUN 返回 404；REFUSED_TERMINAL 返回 409（已处于终态）；
     * CONFLICT 返回 409（并发中已被领取或已结束，或出现 QUEUED 却带 owner 的异常行）；
     * CANCEL_REQUESTED（运行中转为取消中）、ALREADY_CANCELLING（已在取消中，重复调用不写库）、
     * CANCELLED_UNSTARTED（尚未被领取，直接转为已取消）都返回 202 并带上当前状态名，
     * 202 只表示请求已受理，终态需要继续轮询。操作人只从登录会话取，不接受请求体或模型输出。
     */
    @Operation(summary = "协作式取消（受控过程 ops_request_cancel；202=受理≠完成）")
    @RequestMapping(value = "/diagnoses/{runId}/cancel", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<CommonResult<Map<String, Object>>> cancel(@PathVariable("runId") Long runId) {
        // 🔴 MO-Fix-K：同 repair-plan 家族的资源位校验（真 HTTP 档位，与 OpsHttpStatusAdvice 口径一致）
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
            // 会话里有用户对象却缺 id：按未登录处理，避免写出 admin:null 或在拆箱时 NPE
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态"));
        }
        return diagnosisService.cancel(runId, actor(adminId));
    }

    /**
     * 组装“过程返回未登记结果码”时的错误消息：上面各分支已拦下所有已知结果码，走到这里的都是契约外的新码或缺码。
     *
     * <p>消息格式为“结果码：说明”，把语义结果码放在冒号前。前端约定按冒号切分、取第一段作为机器码，
     * 这样对所有结果码都成立，不需要为 WRITE_FAILED 单独取第二段。结果码缺失（null 或空）时没有具体码可用，
     * 退回 WRITE_FAILED，第一段仍是机器码。冒号使用全角，与既有消息保持一致。
     *
     * <p>F-P3-3 起业务类在取消结果码未登记时调用本方法；方法仍是纯函数，单元测试直接钉它的五种输入。
     */
    public static String cancelUnmappedResultMessage(String resultCode, String reason) {
        return OpsViewNormals.cancelUnmappedResultMessage(resultCode, reason);
    }

    // ------------------------------------------------------------------ 签发 SSE 短期票（POST）

    /**
     * 签发诊断 SSE 连接用的短期票：请求体为空，路径只带 runId。
     *
     * <p>票的签发方只有 portal 一处（本服务不读取签票密钥 ticket-secret，见 PortalAiTicketClient 的说明），
     * 本接口只做三件事：确认运行确实存在（不存在返回 404，不为任意 id 签票）；从登录会话取管理员 id
     * 转调内部换票接口，有效期按契约收窄到 60 秒；把 portal 返回的 ticket 与 expiresIn 改名为
     * ticket 与 expires_in。拿不到票（portal 不可用、返回非 200、缺少 ticket）时返回 503
     * OPS_TICKET_UNAVAILABLE，不把异常包装成 500，也不下发空票。
     *
     * <p>注意：票本身不绑定 runId。portal 的换票请求没有运行维度，mall-ai 只校验票是否有效；
     * 一次性使用、60 秒过期、第二次连接被拒绝这些行为由前端侧校验。后端没有新增“校验即失效”的逻辑，
     * 因为已有的校验接口不消费票，一旦消费会打断同一张票在多个 AI 对话接口之间的复用。
     */
    @Operation(summary = "签发诊断 SSE 短期票（60 s；仅有效 run）")
    @RequestMapping(value = "/diagnosis-tickets/{runId}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> diagnosisTicket(@PathVariable("runId") String runId) {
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
            // 会话里有用户对象却缺 id：按未登录处理，避免拆箱时 NPE
            return CommonResult.failed(ResultCode.UNAUTHORIZED, "OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        return diagnosisService.diagnosisTicket(runId, adminId);
    }

    /** 审计 actor 与取消 actor 的统一拼法：只从接口类拿到的登录用户 id 生成，不读请求体。 */
    private static String actor(long adminId) {
        return "admin:" + adminId;
    }
}
