package com.dev.mall.admin.ops.diagnosis;

import com.dev.mall.admin.ops.common.OpsViewNormals;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.common.trace.W3cTraceContext;
import com.dev.mall.admin.ai.dto.AiTicketOperatorRequest;
import com.dev.mall.admin.shared.client.PortalAiTicketClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 诊断触发与多 Agent 运行视图的业务层（F-P3-3 从 {@code OpsDiagnosisController} 原样搬出）。
 *
 * <p>负责事务编排、建 run/写审计/推进事件状态、活动 run 去重与唯一键冲突回读、取消结果码映射、
 * 签票、详情/Agent/消息/事件/导出五个读时视图的组装，以及状态名与 JSON 工具。SQL 在
 * {@link OpsDiagnosisRepository}；接口类只留取登录人、查权限与转交。
 *
 * <p>⚠️ 本类不做权限检查，也**只允许 {@code OpsDiagnosisController} 调用**：它含三个写方法，
 * 调用方必须先过 {@code OpsPermissionChecker.Kind.EXECUTE} 资源位。
 *
 * <p>事务边界与拆分前一致：建 run 的三个写落在同一个连接、同一个提交点；唯一键冲突时先回滚再回读
 * 先到者。失败路径先 {@code rollback} 再恢复自动提交（2026-12-13 批后修复），正常路径的提交点不变。
 */
@Service
public class OpsDiagnosisService {

    private static final Logger LOGGER = LoggerFactory.getLogger("com.dev.mall.admin.ops.diagnosis.OpsDiagnosisController");
    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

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
    /** 运行列表的 status 筛选值不在字典内，返回 400。 */
    private static final IErrorCode RUN_STATUS_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "OPS_RUN_STATUS_INVALID: status 只能是运行状态名或 1~7";
        }
    };
    /** 事件时间线读口的 sinceSeq 为负数，返回 400。 */
    private static final IErrorCode SINCE_SEQ_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "OPS_SINCE_SEQ_INVALID: sinceSeq 不能为负数";
        }
    };
    /** 事件时间线读口的 limit 越界（1~500），返回 400。 */
    private static final IErrorCode LIMIT_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "OPS_LIMIT_INVALID: limit 必须在 1~500 之间";
        }
    };
    /** 运行列表分页参数越界（正常 HTTP 请求先被 RequestParamGuardInterceptor 拦下），返回 400。 */
    private static final IErrorCode PAGE_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "OPS_PAGE_INVALID: pageNum 从 1 开始，pageSize 必须在 1~100 之间";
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

    /** 运行导出包的 schema 版本（与 /ops/observability 的 schema_version 同为 v1 风格）。 */
    private static final String EXPORT_SCHEMA_VERSION = "v1";

    /** 导出 run 块从详情里保留的非敏感标量字段（假设/诊断/step_trace/agents_summary 另有顶层块）。 */
    private static final List<String> EXPORT_RUN_KEYS = List.of(
            "run_id", "incident_id", "status", "model_version", "create_time", "queued_at",
            "started_at", "queue_deadline_at", "deadline_at", "convergence_deadline_at",
            "finished_at", "terminal_reason", "snapshot_version", "plan_generation_status",
            "plan_generation_reason", "last_event_seq", "last_progress_at", "health_reason");

    /** token 计数与 digest 是 llm.completed 的合法可观测字段，导出脱敏时保留。 */
    private static final Set<String> EXPORT_SAFE_TOKEN_KEYS = Set.of(
            "prompttokens", "completiontokens", "totaltokens", "promptdigest", "responsedigest",
            "tokens");

    /** 运行状态码与名称的对应：1 排队 / 2 运行中 / 3 完成 / 4 失败 / 5 证据不足 / 6 取消中 / 7 已取消。 */
    private static final Map<Integer, String> RUN_STATUS = Map.of(
            1, "QUEUED", 2, "RUNNING", 3, "DONE", 4, "FAILED",
            5, "INSUFFICIENT_EVIDENCE", 6, "CANCELLING", 7, "CANCELLED");

    /** 仅用于审计明细与事件 payload 的 JSON 读写。 */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DataSource dataSource;
    private final OpsDiagnosisRepository repository;
    private final PortalAiTicketClient portalAiTicketClient;
    /** L1c：建 run 时把触发请求的 traceparent 记进 `ops_diagnosis_run.trace_id`；可以缺失。 */
    private final Tracer tracer;

    public OpsDiagnosisService(DataSource dataSource,
                               OpsDiagnosisRepository repository,
                               PortalAiTicketClient portalAiTicketClient,
                               ObjectProvider<Tracer> tracerProvider) {
        this.dataSource = dataSource;
        this.repository = repository;
        this.portalAiTicketClient = portalAiTicketClient;
        this.tracer = tracerProvider == null ? null : tracerProvider.getIfAvailable();
    }

    // ------------------------------------------------------------------ 创建运行（POST）

    /**
     * 触发诊断：返回 202 表示已受理，运行状态为 QUEUED。同一故障事件只允许一个活动运行，
     * 重复或并发请求返回已有的 run_id。
     */
    public ResponseEntity<CommonResult<Map<String, Object>>> diagnose(String incidentNo, String actor) {
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> incident = repository.incidentIdByNo(c, incidentNo);
            if (incident == null) {
                return ResponseEntity.ok(CommonResult.failed(INCIDENT_NOT_FOUND));
            }
            long incidentId = ((Number) incident.get("id")).longValue();

            Map<String, Object> existing = repository.activeRun(c, incidentId);
            if (existing != null) {
                return accepted(existing);
            }

            c.setAutoCommit(false);
            boolean committed = false;
            try {
                long runId = repository.insertRun(c, incidentId, currentTraceparent());
                insertCreateAudit(c, incidentId, incidentNo, runId, actor);
                repository.advanceIncidentToInProgress(c, incidentId);
                c.commit();
                committed = true;
                return accepted(Map.of("id", runId, "status", 1));
            } catch (SQLIntegrityConstraintViolationException dup) {
                // 并发重复提交：后到者违反唯一索引 uk_ops_run_active（MySQL 1062，InnoDB 会等先到者提交后才报错），
                // 回读先到者的运行并返回同一个 run_id
                c.rollback();
                Map<String, Object> winner = repository.activeRun(c, incidentId);
                if (winner == null) {
                    throw dup;
                }
                return accepted(winner);
            } finally {
                // 没有成功提交过就先撤销：否则 setAutoCommit(true) 会把半截写入当成提交
                if (!committed) {
                    try {
                        c.rollback();
                    } catch (SQLException rollbackError) {
                        LOGGER.error("ROLLBACK_FAILED（ops 诊断面，详见服务端日志）", rollbackError);
                    }
                }
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 诊断面，详见服务端日志）", e);
            return ResponseEntity.ok(CommonResult.failed("WRITE_FAILED"));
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
     * 写入创建运行的审计行。操作人只从接口类传入的登录身份取，不读请求体；与运行记录同一提交点。
     * 审计失败时由外层统一 {@code rollback}（2026-12-13 批后修复），本方法不提交。
     */
    private void insertCreateAudit(Connection c, long incidentId, String incidentNo, long runId, String actor)
            throws SQLException {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("incident_no", incidentNo);
        detail.put("run_id", runId);
        detail.put("trigger", "POST /ops/incidents/{incidentNo}/diagnose");
        String detailJson;
        try {
            detailJson = MAPPER.writeValueAsString(detail);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("审计 detail 序列化失败：" + e.getMessage(), e);
        }
        // event_key 形如 run:{id}:CREATE:{actor}:trigger；唯一性由运行 id 承担。
        repository.insertCreateAudit(c, incidentId, actor, detailJson,
                "run:" + runId + ":CREATE:" + actor + ":trigger");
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

    /**
     * 全局运行列表（跨事件）：可选按状态与事件号精确筛选，按 create_time DESC, id DESC 分页。
     * status 接受状态名（RUN_STATUS 字典）或存储值 1~7；空结果返回空页而不是 404。
     */
    public CommonResult<CommonPage<Map<String, Object>>> listRuns(
            String status, String incidentNo, Integer pageNum, Integer pageSize) {
        Integer statusValue = null;
        if (status != null && !status.trim().isEmpty()) {
            statusValue = runStatusCode(status.trim());
            if (statusValue == null) {
                return CommonResult.failed(RUN_STATUS_INVALID);
            }
        }
        int page = pageNum == null ? 1 : pageNum;
        int size = pageSize == null ? 20 : pageSize;
        if (page < 1 || size < 1 || size > 100) {
            return CommonResult.failed(PAGE_INVALID);
        }
        String incidentFilter = incidentNo == null || incidentNo.trim().isEmpty() ? null : incidentNo.trim();
        try (Connection c = dataSource.getConnection()) {
            long total = repository.countRuns(c, statusValue, incidentFilter);
            List<Map<String, Object>> rows = total == 0 ? new ArrayList<>()
                    : repository.listRuns(c, statusValue, incidentFilter, (page - 1) * size, size);
            CommonPage<Map<String, Object>> result = new CommonPage<>();
            result.setPageNum(page);
            result.setPageSize(size);
            result.setTotal(total);
            result.setTotalPage((int) Math.ceil(total / (double) size));
            result.setList(rows);
            return CommonResult.success(result);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 诊断面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 运行详情，供轮询使用：返回状态、假设、缺失证据、诊断结论、步骤轨迹，以及从事件流即时拼装的 Agent 概要。 */
    public CommonResult<Map<String, Object>> detail(Long runId) {
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> run = repository.runById(c, runId);
            if (run == null) {
                return CommonResult.failed(RUN_NOT_FOUND);
            }
            List<Map<String, Object>> events = repository.events(c, runId);
            return CommonResult.success(detailData(run, assembleAgents(events)));
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 诊断面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 详情返回体的组装：detail 与 export 共用，保证 run 字段/假设/诊断/step_trace/agents_summary 同源。 */
    private Map<String, Object> detailData(Map<String, Object> run, List<Map<String, Object>> agents) {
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
        List<Map<String, Object>> summary = new ArrayList<>();
        for (Map<String, Object> agent : agents) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("agent_id", agent.get("agent_id"));
            row.put("role", agent.get("role"));
            row.put("status", agent.get("status"));
            summary.add(row);
        }
        data.put("agents_summary", summary);
        return data;
    }

    /**
     * 运行事件时间线只读：返回 seq > sinceSeq 的普通诊断事件（event_class=1，账务事件不下发），
     * 按 seq 升序；ts 取事件行 create_time（本地时间 ISO 字符串），不是读取时刻。
     * sinceSeq 默认 0、不能为负；limit 默认 200、范围 1~500（超限 400）。
     */
    public CommonResult<Map<String, Object>> events(Long runId, Long sinceSeq, Integer limit) {
        long since = sinceSeq == null ? 0L : sinceSeq;
        int max = limit == null ? 200 : limit;
        if (since < 0) {
            return CommonResult.failed(SINCE_SEQ_INVALID);
        }
        if (max < 1 || max > 500) {
            return CommonResult.failed(LIMIT_INVALID);
        }
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> run = repository.runById(c, runId);
            if (run == null) {
                return CommonResult.failed(RUN_NOT_FOUND);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("run_id", run.get("id"));
            data.put("last_event_seq", run.get("last_event_seq"));
            data.put("events", assembleEvents(repository.eventsSince(c, runId, since, max)));
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 诊断面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /** 各 Agent 的状态视图：读取时由 agent.started、agent.handoff、tool.completed、evidence.added、agent.completed、agent.failed 六类事件拼装。 */
    public CommonResult<List<Map<String, Object>>> agents(Long runId) {
        try (Connection c = dataSource.getConnection()) {
            if (!repository.runExists(c, runId)) {
                return CommonResult.failed(RUN_NOT_FOUND);
            }
            return CommonResult.success(assembleAgents(repository.events(c, runId)));
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 诊断面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    /**
     * 任务委派与结果回传消息：读取时从事件流拼装，agent.handoff 事件转成 dispatch 类型，
     * agent.message 按原内容返回。分页在内存中完成，页码越界时返回空页而不是报错。
     */
    public CommonResult<CommonPage<Map<String, Object>>> messages(Long runId, Integer pageNum, Integer pageSize) {
        try (Connection c = dataSource.getConnection()) {
            if (!repository.runExists(c, runId)) {
                return CommonResult.failed(RUN_NOT_FOUND);
            }
            List<Map<String, Object>> all = assembleMessages(repository.events(c, runId));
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

    /**
     * 运行导出（只读脱敏 JSON 包）：复用详情/Agent/消息/事件四套组装函数，导出前后口径同源；
     * events 只含 event_class=1 全量、按 seq 升序；导出内容递归过滤凭据与原始提示词/响应键。
     * ⛔ 不提供 DELETE /ops/diagnoses/{runId}（诊断运行属审计证据）。
     */
    public CommonResult<Map<String, Object>> export(Long runId) {
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> run = repository.runById(c, runId);
            if (run == null) {
                return CommonResult.failed(RUN_NOT_FOUND);
            }
            List<Map<String, Object>> events = repository.events(c, runId);
            List<Map<String, Object>> agents = assembleAgents(events);
            List<Map<String, Object>> exportEvents = assembleEvents(repository.eventsAll(c, runId));
            List<Map<String, Object>> messages = assembleMessages(events);
            Map<String, Object> detail = detailData(run, agents);

            Map<String, Object> runBlock = new LinkedHashMap<>();
            for (String key : EXPORT_RUN_KEYS) {
                runBlock.put(key, detail.get(key));
            }
            runBlock.put("step_count", exportEvents.size());
            runBlock.put("duration_ms", durationMillis(run.get("create_time"), run.get("finished_at")));

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("schema_version", EXPORT_SCHEMA_VERSION);
            data.put("exported_at", DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
            data.put("run", runBlock);
            data.put("hypotheses", detail.get("hypotheses"));
            data.put("missing_evidence", detail.get("missing_evidence"));
            data.put("diagnosis", detail.get("diagnosis"));
            data.put("step_trace", detail.get("step_trace"));
            data.put("agents", agents);
            data.put("messages", messages);
            data.put("events", exportEvents);
            @SuppressWarnings("unchecked")
            Map<String, Object> sanitized = (Map<String, Object>) sanitizeExport(data);
            return CommonResult.success(sanitized);
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 诊断面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
    }

    // ------------------------------------------------------------------ 取消运行（POST）

    /**
     * 协作式取消：只调用受限存储过程 {@code ops_request_cancel(p_run_id, p_actor)}，不直接 UPDATE 运行状态。
     *
     * <p>过程结果码与响应一一对应：NO_SUCH_RUN 返回 404；REFUSED_TERMINAL 返回 409（已处于终态）；
     * CONFLICT 返回 409（并发中已被领取或已结束，或出现 QUEUED 却带 owner 的异常行）；
     * CANCEL_REQUESTED、ALREADY_CANCELLING、CANCELLED_UNSTARTED 都返回 202 并带上当前状态名，
     * 202 只表示请求已受理，终态需要继续轮询。操作人只从接口类传入的登录身份取。
     */
    public ResponseEntity<CommonResult<Map<String, Object>>> cancel(Long runId, String actor) {
        try (Connection c = dataSource.getConnection()) {
            OpsDiagnosisRepository.CancelOutcome outcome = repository.requestCancel(c, runId, actor);
            if (outcome.protocolError() != null) {
                return ResponseEntity.ok(CommonResult.failed(
                        "WRITE_FAILED：" + protocolErrorMessage(outcome.protocolError())));
            }
            String resultCode = outcome.resultCode();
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
                data.put("status", outcome.statusName());
                // 202 响应带 Location 头；终态需要轮询详情接口获取
                return ResponseEntity.status(HttpStatus.ACCEPTED)
                        .header("Location", "/ops/diagnoses/" + runId)
                        .body(CommonResult.success(data));
            }
            return ResponseEntity.ok(CommonResult.failed(
                    OpsViewNormals.cancelUnmappedResultMessage(resultCode, outcome.reason())));
        } catch (SQLException e) {
            LOGGER.error("WRITE_FAILED（ops 诊断面，详见服务端日志）", e);
            return ResponseEntity.ok(CommonResult.failed("WRITE_FAILED"));
        }
    }

    /** 取消过程的协议异常：数据层只回稳定码，中文文案在业务层还原（逐字保留既有响应）。 */
    static String protocolErrorMessage(String code) {
        switch (code) {
            case "NO_RESULT_SET":
                return "ops_request_cancel 未返回结果";
            case "EMPTY_RESULT_SET":
                return "ops_request_cancel 结果为空";
            default:
                return code;
        }
    }

    // ------------------------------------------------------------------ 签发 SSE 短期票（POST）

    /**
     * 签发诊断 SSE 连接用的短期票：确认运行确实存在（不存在返回 404，不为任意 id 签票）；
     * 用接口类传入的管理员 id 转调 portal 换票接口，有效期按契约收窄到 60 秒；
     * 拿不到票（portal 不可用、返回非 200、缺少 ticket）时返回 503 OPS_TICKET_UNAVAILABLE，
     * 不把异常包装成 500，也不下发空票。
     */
    public CommonResult<Map<String, Object>> diagnosisTicket(String runId, long adminId) {
        long id;
        try {
            id = Long.parseLong(runId == null ? "" : runId.trim());
        } catch (NumberFormatException e) {
            return CommonResult.failed(RUN_NOT_FOUND);
        }
        try (Connection c = dataSource.getConnection()) {
            if (!repository.runExists(c, id)) {
                return CommonResult.failed(RUN_NOT_FOUND);
            }
        } catch (SQLException e) {
            LOGGER.error("READ_FAILED（ops 诊断面，详见服务端日志）", e);
            return CommonResult.failed("READ_FAILED");
        }
        CommonResult<Map<String, Object>> issued;
        try {
            issued = portalAiTicketClient.operator(
                    new AiTicketOperatorRequest(adminId, SSE_TICKET_TTL_SECONDS));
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

    /** 把事件行（已按 seq 升序）整形成时间线读口/导出共用的事件列表。 */
    private static List<Map<String, Object>> assembleEvents(List<Map<String, Object>> rows) {
        List<Map<String, Object>> events = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("seq", row.get("seq"));
            event.put("event_type", row.get("event_type"));
            event.put("agent_id", row.get("agent_id"));
            event.put("task_id", row.get("task_id"));
            event.put("payload", json(row.get("payload")));
            event.put("ts", iso(row.get("create_time")));
            events.add(event);
        }
        return events;
    }

    /** 把事件流整形成任务委派与结果回传消息（全量、seq 升序）；messages 分页与 export 共用。 */
    private static List<Map<String, Object>> assembleMessages(List<Map<String, Object>> rows) {
        List<Map<String, Object>> all = new ArrayList<>();
        for (Map<String, Object> row : rows) {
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
        return all;
    }

    /** 导出前递归脱敏：凭据类键与原始 prompt/response 键整项丢弃；token 计数/digest 白名单保留。 */
    private static Object sanitizeExport(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof JsonNode node) {
            return sanitizeJsonNode(node);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (isSensitiveExportKey(key)) {
                    continue;
                }
                out.put(key, sanitizeExport(entry.getValue()));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object item : list) {
                out.add(sanitizeExport(item));
            }
            return out;
        }
        return value;
    }

    private static Object sanitizeJsonNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject()) {
            Map<String, Object> out = new LinkedHashMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (isSensitiveExportKey(field.getKey())) {
                    continue;
                }
                out.put(field.getKey(), sanitizeJsonNode(field.getValue()));
            }
            return out;
        }
        if (node.isArray()) {
            List<Object> out = new ArrayList<>();
            for (JsonNode item : node) {
                out.add(sanitizeJsonNode(item));
            }
            return out;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        if (node.isNumber()) {
            return node.asDouble();
        }
        return node.asText();
    }

    /** 敏感键判定：凭据类与原始提示词/响应正文；llm.completed 的 token 计数/digest 键不算。 */
    private static boolean isSensitiveExportKey(String key) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        if (EXPORT_SAFE_TOKEN_KEYS.contains(lower)) {
            return false;
        }
        if (lower.contains("password") || lower.contains("passwd") || lower.contains("secret")
                || lower.contains("credential") || lower.contains("apikey")
                || lower.contains("api_key") || lower.contains("authorization")
                || lower.contains("cookie") || lower.contains("jwt")
                || lower.contains("private_key")) {
            return true;
        }
        if (lower.contains("token") || lower.equals("ticket") || lower.endsWith("_ticket")) {
            return true;
        }
        return lower.contains("prompt") || lower.contains("response");
    }

    /** 导出 run 块的时长：finished_at 与 create_time 都非空时取毫秒差，否则 null（与 W-P1 口径一致）。 */
    private static Long durationMillis(Object createTime, Object finishedAt) {
        LocalDateTime start = toLocalDateTime(createTime);
        LocalDateTime end = toLocalDateTime(finishedAt);
        if (start == null || end == null) {
            return null;
        }
        return Duration.between(start, end).toMillis();
    }

    private static LocalDateTime toLocalDateTime(Object value) {
        if (value instanceof Timestamp ts) {
            return ts.toLocalDateTime();
        }
        if (value instanceof LocalDateTime ldt) {
            return ldt;
        }
        if (value instanceof String text) {
            try {
                return LocalDateTime.parse(text.replace(' ', 'T'));
            } catch (RuntimeException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * 把事件流折叠成 Agent 列表：started 建条目，handoff 补目标，tool 与 evidence 事件累加计数，
     * llm.completed 按 agentId 累加 totalTokens 写入 tokens（无该键/无 usage 时保持 null），
     * completed/failed 定终态并计算耗时。
     */
    private List<Map<String, Object>> assembleAgents(List<Map<String, Object>> events) {
        Map<String, Map<String, Object>> agents = new LinkedHashMap<>();
        for (Map<String, Object> row : events) {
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
            } else if ("llm.completed".equals(type)) {
                Map<String, Object> agent = agents.get(text(payload, "agentId"));
                JsonNode totalTokens = payload.get("totalTokens");
                if (agent != null && totalTokens != null && totalTokens.isNumber()) {
                    Object current = agent.get("tokens");
                    long sum = (current instanceof Number ? ((Number) current).longValue() : 0L)
                            + totalTokens.asLong();
                    agent.put("tokens", sum);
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
                agent.put("duration_ms", Duration.between(
                        LocalDateTime.parse((String) started),
                        LocalDateTime.parse(finished)).toMillis());
            }
        }
        return new ArrayList<>(agents.values());
    }

    private static String statusName(int status) {
        String name = RUN_STATUS.get(status);
        return name == null ? "UNKNOWN(" + status + ")" : name;
    }

    /** 把状态名或存储值转成存储值；不在 RUN_STATUS 字典内返回 null。 */
    private static Integer runStatusCode(String status) {
        for (Map.Entry<Integer, String> entry : RUN_STATUS.entrySet()) {
            if (entry.getValue().equals(status)) {
                return entry.getKey();
            }
        }
        try {
            int code = Integer.parseInt(status);
            return RUN_STATUS.containsKey(code) ? code : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 把 DATETIME 列的原始取值转成 ISO 字符串：Connector/J 8 的 getObject 返回 LocalDateTime，这里同时兼容返回 Timestamp 的驱动。 */
    private static String iso(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Timestamp ts) {
            return ts.toLocalDateTime().format(ISO_SECONDS);
        }
        if (value instanceof LocalDateTime ldt) {
            return ldt.format(ISO_SECONDS);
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
}
