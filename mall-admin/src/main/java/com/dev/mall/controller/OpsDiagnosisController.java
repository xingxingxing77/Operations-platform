package com.dev.mall.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.OpsPermissionChecker;
import com.dev.mall.service.UmsAdminService;
import com.dev.mall.common.trace.W3cTraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.dev.mall.dto.AiTicketOperatorRequest;
import com.dev.mall.feign.PortalAiTicketClient;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.sql.DataSource;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MallOps 诊断的触发入口与多 Agent 运行视图。
 *
 * <p>对外六个接口：创建运行（202 表示已受理，不代表已完成；同一故障事件同时只允许一个活动运行，
 * 重复或并发请求返回已存在的那次运行）、运行详情、各 Agent 状态、任务委派消息（后两者在读取时
 * 从 ops_diagnosis_event 事件流即时拼装）、取消运行、签发诊断 SSE 用的短期票。
 *
 * <p>触发只写入运行记录（状态 QUEUED），真正的执行由外部命令行任务 jobs.ops_diagnose 拉起。
 * 创建运行与 ops_audit_event 审计行在同一事务内提交；操作人只从登录会话取，不接受请求体传入。
 * ops 系列表没有 MyBatis 映射，因此直接用 JDBC 访问：参数走占位符，SQL 片段都是常量字符串。
 *
 * <p>整个类由配置开关 mall.ops.enabled 控制：开关关闭时该路由不注册，访问得到 404。
 */
@Controller
@Hidden
@Tag(name = "OpsDiagnosisController", description = "MallOps 诊断触发与多 Agent 运行视图")
@RequestMapping("/ops")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsDiagnosisController {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpsDiagnosisController.class);

    /** 故障事件不存在，返回 404。 */
    private static final IErrorCode INCIDENT_NOT_FOUND = new IErrorCode() {
        @Override
        public long getCode() {
            return 404;
        }

        @Override
        public String getMessage() {
            return "OPS_INCIDENT_NOT_FOUND";
        }
    };
    /** 运行记录不存在，返回 404。 */
    private static final IErrorCode RUN_NOT_FOUND = new IErrorCode() {
        @Override
        public long getCode() {
            return 404;
        }

        @Override
        public String getMessage() {
            return "OPS_RUN_NOT_FOUND";
        }
    };
    /** 运行已处于终态，不允许取消，返回 409。 */
    private static final IErrorCode RUN_NOT_CANCELLABLE = new IErrorCode() {
        @Override
        public long getCode() {
            return 409;
        }

        @Override
        public String getMessage() {
            return "OPS_RUN_NOT_CANCELLABLE";
        }
    };
    /** 取消冲突：并发中状态已经变化，或出现 QUEUED 却带 owner 的异常行，返回 409，不当作受理成功。 */
    private static final IErrorCode CANCEL_CONFLICT = new IErrorCode() {
        @Override
        public long getCode() {
            return 409;
        }

        @Override
        public String getMessage() {
            return "OPS_RUN_CANCEL_CONFLICT";
        }
    };
    /** 签发接口拿不到票（portal 不可用、返回非 200、响应缺少 ticket），返回 503，不抛 500，也不下发空票。 */
    private static final IErrorCode TICKET_UNAVAILABLE = new IErrorCode() {
        @Override
        public long getCode() {
            return 503;
        }

        @Override
        public String getMessage() {
            return "OPS_TICKET_UNAVAILABLE";
        }
    };
    /** 诊断 SSE 短期票的有效期（秒）。刻意短于运营票默认的 300 秒。 */
    private static final int SSE_TICKET_TTL_SECONDS = 60;

    /** 运行状态码与名称的对应：1 排队 / 2 运行中 / 3 完成 / 4 失败 / 5 证据不足 / 6 取消中 / 7 已取消。 */
    private static final Map<Integer, String> RUN_STATUS = Map.of(
            1, "QUEUED", 2, "RUNNING", 3, "DONE", 4, "FAILED",
            5, "INSUFFICIENT_EVIDENCE", 6, "CANCELLING", 7, "CANCELLED");
    /** 视为“仍在进行”的状态集合（1 排队、2 运行中、6 取消中），与 active_incident 生成列的判断保持一致。 */
    private static final String ACTIVE_SET = "(1, 2, 6)";

    /** 仅用于审计明细与事件 payload 的 JSON 读写。 */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private DataSource dataSource;
    @Autowired
    private PortalAiTicketClient portalAiTicketClient;
    @Autowired
    private UmsAdminService umsAdminService;
    /** L1c：建 run 时把触发请求的 traceparent 记进 `ops_diagnosis_run.trace_id`，worker 据此写关系行。 */
    @Autowired(required = false)
    private Tracer tracer;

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
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> incident = jdbcOne(c, "SELECT id FROM ops_incident WHERE incident_no = ?",
                    incidentNo);
            if (incident == null) {
                return ResponseEntity.ok(CommonResult.failed(INCIDENT_NOT_FOUND));
            }
            long incidentId = ((Number) incident.get("id")).longValue();

            Map<String, Object> existing = activeRun(c, incidentId);
            if (existing != null) {
                return accepted(existing);
            }

            c.setAutoCommit(false);
            try {
                long runId = insertRun(c, incidentId);
                insertCreateAudit(c, incidentId, incidentNo, runId);
                advanceIncidentToInProgress(c, incidentId);
                c.commit();
                return accepted(Map.of("id", runId, "status", 1));
            } catch (SQLIntegrityConstraintViolationException dup) {
                // 并发重复提交：后到者违反唯一索引 uk_ops_run_active（MySQL 1062，InnoDB 会等先到者提交后才报错），
                // 回读先到者的运行并返回同一个 run_id
                c.rollback();
                Map<String, Object> winner = activeRun(c, incidentId);
                if (winner == null) {
                    throw dup;
                }
                return accepted(winner);
            } finally {
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 诊断面，详见服务端日志）", e);
            return ResponseEntity.ok(CommonResult.failed("WRITE_FAILED"));
        }
    }

    /**
     * 把故障事件状态从 OPEN(1) 推进到 IN_PROGRESS(2)：触发者记为系统，前提是运行已经创建。
     *
     * <p>用条件更新实现，只从 OPEN 推进：事件已处于其它状态（2/3/4/5）时命中 0 行、不做修改，
     * 因此重复或并发触发的第二次天然是空操作，既不覆盖终态也不回退。该方法与创建运行在同一事务内，
     * 事务回滚时状态一并退回。这里不单独写审计行：审计动作枚举里没有对应的状态流转取值，
     * 创建运行时那条 CREATE 审计的 detail.trigger 已经记录了触发来源。
     */
    private void advanceIncidentToInProgress(Connection c, long incidentId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE ops_incident SET status = 2 WHERE id = ? AND status = 1")) {
            ps.setLong(1, incidentId);
            ps.executeUpdate();
        }
    }

    /** 插入一条运行记录并返回自增主键；取不到主键视为失败。 */
    private long insertRun(Connection c, long incidentId) throws SQLException {
        // 补课线 L0a：受理时固定排队截止（120s）与收敛 SLO 截止（+5s）；领取后由过程改写为执行截止 + 5s
        // L1c：同时记下触发请求的 traceparent，后台 worker 用它写「触发 trace → 运行根 trace」关系行
        String traceparent = currentTraceparent();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ops_diagnosis_run (incident_id, trace_id, queue_deadline_at, convergence_deadline_at)"
                        + " VALUES (?, ?, DATE_ADD(NOW(), INTERVAL 120 SECOND),"
                        + " DATE_ADD(DATE_ADD(NOW(), INTERVAL 120 SECOND), INTERVAL 5 SECOND))",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, incidentId);
            if (traceparent == null) {
                ps.setNull(2, Types.VARCHAR);
            } else {
                ps.setString(2, traceparent);
            }
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("建 run 未取得自增 id");
                }
                return keys.getLong(1);
            }
        }
    }

    /** 当前请求的 W3C traceparent；无 tracer/无当前 span 时返回 null（⛔ 编一个头）。 */
    private String currentTraceparent() {
        if (tracer == null) {
            return null;
        }
        Span span = tracer.currentSpan();
        if (span == null) {
            return null;
        }
        io.micrometer.tracing.TraceContext context = span.context();
        return W3cTraceContext.format(context.traceId(), context.spanId(), context.sampled());
    }

    /**
     * 写入创建运行的审计行。操作人只从登录会话取，不读请求体；与运行记录同事务，保证有运行就必有审计。
     *
     * <p>event_key 形如 {@code run:{id}:CREATE:{actor}:trigger}。该接口没有幂等键，最后一段固定为 trigger，
     * 唯一性由运行 id 承担：同一运行的重复创建在去重分支就被拦下，不会走到这里。
     */
    private void insertCreateAudit(Connection c, long incidentId, String incidentNo, long runId) throws SQLException {
        String actor = "admin:" + StpUtil.getLoginIdAsString();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("incident_no", incidentNo);
        detail.put("run_id", runId);
        detail.put("trigger", "POST /ops/incidents/{incidentNo}/diagnose");
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ops_audit_event (incident_id, actor, action, before_state, after_state, detail, event_key)"
                        + " VALUES (?, ?, 'CREATE', NULL, 'QUEUED', ?, ?)")) {
            ps.setLong(1, incidentId);
            ps.setString(2, actor);
            ps.setString(3, MAPPER.writeValueAsString(detail));
            ps.setString(4, "run:" + runId + ":CREATE:" + actor + ":trigger");
            ps.executeUpdate();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("审计 detail 序列化失败：" + e.getMessage(), e);
        }
    }

    /** 查询该故障事件当前的活动运行（排队、运行中、取消中之一）。 */
    private Map<String, Object> activeRun(Connection c, long incidentId) throws SQLException {
        return jdbcOne(c, "SELECT id, status FROM ops_diagnosis_run WHERE incident_id = ?"
                + " AND status IN " + ACTIVE_SET + " LIMIT 1", incidentId);
    }

    /** 组装 202 受理响应：返回 run_id、状态名与轮询地址，并在 Location 头给出同一个轮询地址。 */
    private ResponseEntity<CommonResult<Map<String, Object>>> accepted(Map<String, Object> run) {
        long runId = ((Number) run.get("id")).longValue();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("run_id", runId);
        data.put("status", statusName(((Number) run.get("status")).intValue()));
        data.put("poll_url", "/ops/diagnoses/" + runId);
        // 202 响应带 Location 头，指向可用于轮询的详情接口
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header("Location", "/ops/diagnoses/" + runId)
                .body(CommonResult.success(data));
    }

    // ------------------------------------------------------------------ 查询接口（GET）

    /** 运行详情，供轮询使用：返回状态、假设、缺失证据、诊断结论、步骤轨迹，以及从事件流即时拼装的 Agent 概要。 */
    @Operation(summary = "诊断运行详情（轮询兜底）")
    @RequestMapping(value = "/diagnoses/{runId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> detail(@PathVariable("runId") Long runId) {
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> run = jdbcOne(c, "SELECT id, incident_id, status, hypotheses, missing_evidence,"
                    + " diagnosis, step_trace, model_version, create_time, finished_at,"
                    + " queue_deadline_at, started_at, deadline_at, convergence_deadline_at,"
                    + " terminal_reason, snapshot_version, plan_generation_status, plan_generation_reason,"
                    + " last_event_seq, heartbeat_at,"
                    + " CASE WHEN status = 1 AND queue_deadline_at < NOW() THEN 'QUEUE_TIMEOUT'"
                    + "      WHEN status IN (2, 6) AND deadline_at < NOW() THEN 'EXECUTION_DEADLINE_EXCEEDED'"
                    + "      WHEN status IN (2, 6) AND lease_until < NOW() THEN 'LEASE_EXPIRED'"
                    + "      ELSE NULL END AS health_reason"
                    + " FROM ops_diagnosis_run WHERE id = ?", runId);
            if (run == null) {
                return CommonResult.failed(RUN_NOT_FOUND);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("run_id", run.get("id"));
            data.put("incident_id", run.get("incident_id"));
            data.put("status", statusName(((Number) run.get("status")).intValue()));
            data.put("hypotheses", json(run.get("hypotheses")));
            data.put("missing_evidence", json(run.get("missing_evidence")));
            data.put("diagnosis", json(run.get("diagnosis")));
            data.put("step_trace", json(run.get("step_trace")));
            data.put("model_version", run.get("model_version"));
            data.put("create_time", run.get("create_time"));
            data.put("queued_at", run.get("create_time"));
            data.put("started_at", run.get("started_at"));
            data.put("queue_deadline_at", run.get("queue_deadline_at"));
            data.put("deadline_at", run.get("deadline_at"));
            data.put("convergence_deadline_at", run.get("convergence_deadline_at"));
            data.put("finished_at", run.get("finished_at"));
            data.put("terminal_reason", run.get("terminal_reason"));
            data.put("snapshot_version", run.get("snapshot_version"));
            data.put("plan_generation_status", run.get("plan_generation_status"));
            data.put("plan_generation_reason", run.get("plan_generation_reason"));
            data.put("last_event_seq", run.get("last_event_seq"));
            data.put("last_progress_at", run.get("heartbeat_at"));
            data.put("health_reason", run.get("health_reason"));
            List<Map<String, Object>> agents = assembleAgents(c, runId);
            List<Map<String, Object>> summary = new ArrayList<>();
            for (Map<String, Object> agent : agents) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("agent_id", agent.get("agent_id"));
                row.put("role", agent.get("role"));
                row.put("status", agent.get("status"));
                summary.add(row);
            }
            data.put("agents_summary", summary);
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 诊断面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 各 Agent 的状态视图：读取时由 agent.started、agent.handoff、tool.completed、evidence.added、agent.completed、agent.failed 六类事件拼装。 */
    @Operation(summary = "Agent 运行视图（读时组装）")
    @RequestMapping(value = "/diagnoses/{runId}/agents", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> agents(@PathVariable("runId") Long runId) {
        try (Connection c = dataSource.getConnection()) {
            if (!runExists(c, runId)) {
                return CommonResult.failed(RUN_NOT_FOUND);
            }
            return CommonResult.success(assembleAgents(c, runId));
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 诊断面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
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
        try (Connection c = dataSource.getConnection()) {
            if (!runExists(c, runId)) {
                return CommonResult.failed(RUN_NOT_FOUND);
            }
            List<Map<String, Object>> all = new ArrayList<>();
            for (Map<String, Object> row : events(c, runId)) {
                String type = (String) row.get("event_type");
                if (!"agent.handoff".equals(type) && !"agent.message".equals(type)) {
                    continue;
                }
                JsonNode payload = json(row.get("payload"));
                Map<String, Object> msg = new LinkedHashMap<>();
                msg.put("seq", row.get("seq"));
                msg.put("from", payload == null ? null : text(payload, "from"));
                msg.put("to", payload == null ? null : text(payload, "to"));
                msg.put("task_id", row.get("task_id"));
                msg.put("kind", "agent.handoff".equals(type) ? "dispatch"
                        : (payload == null ? null : text(payload, "kind")));
                msg.put("summary", payload == null ? null
                        : ("agent.handoff".equals(type) ? text(payload, "objective") : text(payload, "summary")));
                msg.put("ts", iso(row.get("create_time")));
                all.add(msg);
            }
            int from = Math.min((pageNum - 1) * pageSize, all.size());
            int to = Math.min(from + pageSize, all.size());
            CommonPage<Map<String, Object>> page = new CommonPage<>();
            page.setPageNum(pageNum);
            page.setPageSize(pageSize);
            page.setTotal((long) all.size());
            page.setTotalPage((int) Math.ceil(all.size() / (double) pageSize));
            page.setList(new ArrayList<>(all.subList(from, to)));
            return CommonResult.success(page);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 诊断面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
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
        String actor = "admin:" + StpUtil.getLoginIdAsString();
        try (Connection c = dataSource.getConnection();
             CallableStatement cs = c.prepareCall("{CALL ops_request_cancel(?, ?)}")) {
            cs.setLong(1, runId);
            cs.setString(2, actor);
            cs.execute();
            ResultSet rs = cs.getResultSet();
            while (rs == null && cs.getMoreResults()) {
                rs = cs.getResultSet(); // 驱动可能先返回更新计数，继续向后取到过程末尾那条 SELECT 结果
            }
            String resultCode;
            String reason;
            String statusName;
            if (rs == null) {
                return ResponseEntity.ok(CommonResult.failed(
                        "WRITE_FAILED：ops_request_cancel 未返回结果"));
            }
            try (ResultSet result = rs) {
                if (!result.next()) {
                    return ResponseEntity.ok(CommonResult.failed(
                            "WRITE_FAILED：ops_request_cancel 结果为空"));
                }
                resultCode = result.getString("result_code");
                reason = result.getString("reason");
                statusName = result.getString("status_name");
            }
            if ("NO_SUCH_RUN".equals(resultCode)) {
                return ResponseEntity.ok(CommonResult.failed(RUN_NOT_FOUND));
            }
            if ("REFUSED_TERMINAL".equals(resultCode)) {
                return ResponseEntity.ok(CommonResult.failed(RUN_NOT_CANCELLABLE));
            }
            if ("CONFLICT".equals(resultCode)) {
                return ResponseEntity.ok(CommonResult.failed(CANCEL_CONFLICT));
            }
            if ("CANCEL_REQUESTED".equals(resultCode) || "ALREADY_CANCELLING".equals(resultCode)
                    || "CANCELLED_UNSTARTED".equals(resultCode)) {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("run_id", runId);
                data.put("status", statusName);
                // 202 响应带 Location 头；终态需要轮询详情接口获取
                return ResponseEntity.status(HttpStatus.ACCEPTED)
                        .header("Location", "/ops/diagnoses/" + runId)
                        .body(CommonResult.success(data));
            }
            return ResponseEntity.ok(CommonResult.failed(cancelUnmappedResultMessage(resultCode, reason)));
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 诊断面，详见服务端日志）", e);
            return ResponseEntity.ok(CommonResult.failed("WRITE_FAILED"));
        }
    }

    /**
     * 组装“过程返回未登记结果码”时的错误消息：上面各分支已拦下所有已知结果码，走到这里的都是契约外的新码或缺码。
     *
     * <p>消息格式为“结果码：说明”，把语义结果码放在冒号前。前端约定按冒号切分、取第一段作为机器码，
     * 这样对所有结果码都成立，不需要为 WRITE_FAILED 单独取第二段。结果码缺失（null 或空）时没有具体码可用，
     * 退回 WRITE_FAILED，第一段仍是机器码。冒号使用全角，与既有消息保持一致。
     */
    static String cancelUnmappedResultMessage(String resultCode, String reason) {
        String head = (resultCode == null || resultCode.isEmpty()) ? "WRITE_FAILED" : resultCode;
        String detail = (reason == null || reason.isEmpty())
                ? "ops_request_cancel 返回未登记结果" : reason;
        return head + "：" + detail;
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
        long id;
        try {
            id = Long.parseLong(runId == null ? "" : runId.trim());
        } catch (NumberFormatException e) {
            return CommonResult.failed(RUN_NOT_FOUND);
        }
        try (Connection c = dataSource.getConnection()) {
            if (jdbcOne(c, "SELECT id FROM ops_diagnosis_run WHERE id = ?", id) == null) {
                return CommonResult.failed(RUN_NOT_FOUND);
            }
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 诊断面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
        CommonResult<Map<String, Object>> issued;
        try {
            issued = portalAiTicketClient.operator(
                    new AiTicketOperatorRequest(StpUtil.getLoginIdAsLong(), SSE_TICKET_TTL_SECONDS));
        } catch (Exception e) {
            return CommonResult.failed(TICKET_UNAVAILABLE);
        }
        Object ticket = issued == null || issued.getData() == null ? null : issued.getData().get("ticket");
        if (issued == null || issued.getCode() != 200 || ticket == null) {
            return CommonResult.failed(TICKET_UNAVAILABLE);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ticket", ticket);
        data.put("expires_in", issued.getData().get("expiresIn"));
        return CommonResult.success(data);
    }

    // ------------------------------------------------------------------ 视图组装与工具方法

    /** 按 seq 升序取出一次运行的全部事件；各读取时视图都只从这一份事件流组装。 */
    private List<Map<String, Object>> events(Connection c, long runId) throws SQLException {
        return jdbcQuery(c, "SELECT seq, event_type, agent_id, task_id, payload, create_time"
                + " FROM ops_diagnosis_event WHERE run_id = ? ORDER BY seq", runId);
    }

    /** 把事件流折叠成 Agent 列表：started 建条目，handoff 补目标，tool 与 evidence 事件累加计数，completed/failed 定终态并计算耗时。 */
    private List<Map<String, Object>> assembleAgents(Connection c, long runId) throws SQLException {
        Map<String, Map<String, Object>> agents = new LinkedHashMap<>();
        for (Map<String, Object> row : events(c, runId)) {
            String type = (String) row.get("event_type");
            JsonNode payload = json(row.get("payload"));
            if (payload == null) {
                continue;
            }
            if ("agent.started".equals(type)) {
                String agentId = text(payload, "agentId");
                if (agentId == null) {
                    continue;
                }
                String role = text(payload, "role");
                Map<String, Object> agent = new LinkedHashMap<>();
                agent.put("agent_id", agentId);
                agent.put("role", role);
                agent.put("domain", "INVESTIGATOR".equals(role) ? agentId : null);
                agent.put("status", null);
                agent.put("objective", null);
                agent.put("tool_calls", 0);
                agent.put("evidence_ids", new ArrayList<Long>());
                agent.put("duration_ms", null);
                agent.put("tokens", null);
                agent.put("parent_task_id", text(payload, "taskId"));
                agent.put("started_at", iso(row.get("create_time")));
                agent.put("finished_at", null);
                agents.put(agentId, agent);
            } else if ("agent.handoff".equals(type)) {
                Map<String, Object> agent = agents.get(text(payload, "to"));
                if (agent != null) {
                    agent.put("objective", text(payload, "objective"));
                }
            } else if ("tool.completed".equals(type)) {
                Map<String, Object> agent = agents.get(text(payload, "agentId"));
                if (agent != null) {
                    agent.put("tool_calls", (Integer) agent.get("tool_calls") + 1);
                }
            } else if ("evidence.added".equals(type)) {
                Map<String, Object> agent = agents.get(text(payload, "agentId"));
                if (agent != null && payload.has("evidenceId")) {
                    @SuppressWarnings("unchecked")
                    List<Long> ids = (List<Long>) agent.get("evidence_ids");
                    ids.add(payload.get("evidenceId").asLong());
                }
            } else if ("agent.completed".equals(type) || "agent.failed".equals(type)) {
                Map<String, Object> agent = agents.get(text(payload, "agentId"));
                if (agent != null) {
                    agent.put("status", "agent.completed".equals(type)
                            ? text(payload, "status") : "FAILED");
                    agent.put("finished_at", iso(row.get("create_time")));
                }
            }
        }
        for (Map<String, Object> agent : agents.values()) {
            Object started = agent.get("started_at");
            String finished = (String) agent.get("finished_at");
            if (started != null && finished != null) {
                agent.put("duration_ms", java.time.Duration.between(
                        java.time.LocalDateTime.parse((String) started),
                        java.time.LocalDateTime.parse(finished)).toMillis());
            }
        }
        return new ArrayList<>(agents.values());
    }

    private boolean runExists(Connection c, long runId) throws SQLException {
        return jdbcOne(c, "SELECT id FROM ops_diagnosis_run WHERE id = ?", runId) != null;
    }

    private static String statusName(int status) {
        String name = RUN_STATUS.get(status);
        return name == null ? "UNKNOWN(" + status + ")" : name;
    }

    /** 把 DATETIME 列的原始取值转成 ISO 字符串：Connector/J 8 的 getObject 返回 LocalDateTime，这里同时兼容返回 Timestamp 的驱动。 */
    private static String iso(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Timestamp ts) {
            return ts.toLocalDateTime().toString();
        }
        if (value instanceof java.time.LocalDateTime ldt) {
            return ldt.toString();
        }
        return String.valueOf(value);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static JsonNode json(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return MAPPER.readTree(String.valueOf(value));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ JDBC 辅助方法（与 OpsIncidentController 写法一致）

    /** 执行查询，把每行转成“列名小写 → 值”的映射。 */
    private List<Map<String, Object>> jdbcQuery(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                List<Map<String, Object>> rows = new ArrayList<>();
                java.sql.ResultSetMetaData meta = rs.getMetaData();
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

    /** 执行查询并返回第一行，没有结果时返回 null。 */
    private Map<String, Object> jdbcOne(Connection c, String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(c, sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
