package com.dev.mall.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.dev.mall.dto.AiTicketOperatorRequest;
import com.dev.mall.feign.PortalAiTicketClient;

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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MallOps 诊断触发与多 Agent 运行视图（04 §A3 v1.2；卡 M5 步骤 4，M5e）。
 *
 * <p>六口：POST 建 run（202 受理；`active_incident` 生成列兜并发去重——重复/并发请求返回已有 run_id）+
 * GET 详情 / `/agents` / `/messages`（后两者**读时组装**，源 = `ops_diagnosis_event` 事件流）+
 * `/cancel`（MO-D104-WO-2.6 接真：CALL 受控过程 `ops_request_cancel`，2→6 / 1 未领取⇒7 / 终态 409）+
 * `POST /ops/diagnosis-tickets/{runId}`（SSE 短期票，MO-D104-WO-2.5）。
 *
 * <p>触发按决策 4.1=P2：Controller **只建 run 记录**（QUEUED），拉起由外部 CLI（`jobs.ops_diagnose`）执行；
 * 写操作审计（04 §A3「写操作审计」）：建 run 与 `ops_audit_event` 行**同事务**提交（人工轨 actor 只从
 * Sa-Token 可信上下文取）。ops_* 表无 MBG 映射 ⇒ 裸 JDBC（值走占位符；WHERE 片段静态字符串）。
 *
 * <p>整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}：门控关闭 ⇒ 路由不注册（404 语义）。
 */
@Controller
@Hidden
@Tag(name = "OpsDiagnosisController", description = "MallOps 诊断触发与多 Agent 运行视图")
@RequestMapping("/ops")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsDiagnosisController {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpsDiagnosisController.class);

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
    /** 取消冲突（过程 CONFLICT 分支：并发里状态已变 / QUEUED 却带 owner 的畸形行）⇒ 409，⛔ 当成功受理。 */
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
    /** 签票口拿不到票（portal 不可用 / 回非 200 / 缺 ticket）⇒ 结构化 503，⛔ 500、⛔ 空票。 */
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
    /** 04 §A3:66 的 SSE 一次性票 TTL（秒）—— 短票，⛔ 沿用运营票默认 300 s */
    private static final int SSE_TICKET_TTL_SECONDS = 60;

    /** run 状态字典（03 §3.3）：1 QUEUED / 2 RUNNING / 3 DONE / 4 FAILED / 5 INSUFFICIENT_EVIDENCE / 6 CANCELLING / 7 CANCELLED */
    private static final Map<Integer, String> RUN_STATUS = Map.of(
            1, "QUEUED", 2, "RUNNING", 3, "DONE", 4, "FAILED",
            5, "INSUFFICIENT_EVIDENCE", 6, "CANCELLING", 7, "CANCELLED");
    /** 活动集（与 `active_incident` 生成列同口径） */
    private static final String ACTIVE_SET = "(1, 2, 6)";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private DataSource dataSource;
    @Autowired
    private PortalAiTicketClient portalAiTicketClient;

    // ------------------------------------------------------------------ POST 建 run

    /** 触发诊断：202 受理（run=QUEUED）；重复/并发 ⇒ 返回已有 run_id（去重规则 = 一 incident 一活动 run） */
    @Operation(summary = "触发诊断（建 run；202=受理≠完成）")
    @RequestMapping(value = "/incidents/{incidentNo}/diagnose", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<CommonResult<Map<String, Object>>> diagnose(
            @PathVariable("incidentNo") String incidentNo) {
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
                // 并发双发：败者在 uk_ops_run_active 撞 1062（InnoDB 会等胜者提交后报）⇒ 回读胜者返回同一 run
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
     * 03 §4.1 `incident OPEN(1)→IN_PROGRESS(2)`：触发者 = **系统（建 run 时）**、守卫 = run 已创建、
     * 原子性 = 否（本实现与建 run 同事务 —— 比「否」更严的一档，回滚时状态一并回退）。
     *
     * <p>条件更新 ⇒ **只从 OPEN 推**：incident 已 2/3/4/5 一律命中 0 行不改（重复/并发来的第二次天然 no-op），
     * ⛔ 不覆盖终态、⛔ 不回退。该行在 §4.1 里**没有**要求单独审计行（`ops_audit_event.action` 枚举里也没有
     * TRANSITION）——建 run 那条 CREATE 审计的 `detail.trigger` 已把「谁触发」记全。
     */
    private void advanceIncidentToInProgress(Connection c, long incidentId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE ops_incident SET status = 2 WHERE id = ? AND status = 1")) {
            ps.setLong(1, incidentId);
            ps.executeUpdate();
        }
    }

    private long insertRun(Connection c, long incidentId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ops_diagnosis_run (incident_id) VALUES (?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, incidentId);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("建 run 未取得自增 id");
                }
                return keys.getLong(1);
            }
        }
    }

    /**
     * 建 run 的审计行（人工轨；actor 只从 Sa-Token 可信上下文取，⛔ 请求体）。与 run 同事务 ⇒
     * 「有 run 必有审计」。event_key 文法 = `run:{id}:CREATE:{actor}:trigger`（人工轨
     * `{obj}:{id}:{action}:{actor}:{判别项}`；本口无 Idempotency-Key，判别项取固定 `trigger`，
     * 唯一性由 run id 承担——同一 run 的重复建单在去重分支就被挡下，走不到这里）。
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

    private Map<String, Object> activeRun(Connection c, long incidentId) throws SQLException {
        return jdbcOne(c, "SELECT id, status FROM ops_diagnosis_run WHERE incident_id = ?"
                + " AND status IN " + ACTIVE_SET + " LIMIT 1", incidentId);
    }

    private ResponseEntity<CommonResult<Map<String, Object>>> accepted(Map<String, Object> run) {
        long runId = ((Number) run.get("id")).longValue();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("run_id", runId);
        data.put("status", statusName(((Number) run.get("status")).intValue()));
        data.put("poll_url", "/ops/diagnoses/" + runId);
        // WO-4：受理 202 带 Location（轮询口）
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header("Location", "/ops/diagnoses/" + runId)
                .body(CommonResult.success(data));
    }

    // ------------------------------------------------------------------ GET 群

    /** 详情（轮询兜底）：status/hypotheses/step_trace + agents 概要（读时组装自事件流） */
    @Operation(summary = "诊断运行详情（轮询兜底）")
    @RequestMapping(value = "/diagnoses/{runId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> detail(@PathVariable("runId") Long runId) {
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> run = jdbcOne(c, "SELECT id, incident_id, status, hypotheses, missing_evidence,"
                    + " diagnosis, step_trace, model_version, create_time, finished_at"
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
            data.put("finished_at", run.get("finished_at"));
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

    /** 各 Agent 状态视图（v1.2；读时组装：agent.started/handoff/tool.completed/evidence.added/completed/failed） */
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

    /** 任务委派与结果回传（v1.2；读时组装：agent.handoff → dispatch、agent.message 原样） */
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

    // ------------------------------------------------------------------ POST 取消

    /**
     * 协作式取消（04:60；MO-D104-WO-2.6 接真）：写通道 = 受控过程
     * {@code ops_request_cancel(p_run_id, p_actor)} —— run 的 status 不在任何运行账号的列级清单里，
     * 本口**只 CALL、不 UPDATE**。
     *
     * <p>过程的裁决逐支映射：`NO_SUCH_RUN` ⇒ 404；`REFUSED_TERMINAL` ⇒ 409；`CONFLICT` ⇒ 409
     * （并发里已被领取/收口，或 QUEUED 却带 owner 的畸形行）；`CANCEL_REQUESTED`（2→6）/
     * `ALREADY_CANCELLING`（6 幂等零写）/ `CANCELLED_UNSTARTED`（1 未被领取 ⇒ 同事务 6→7）
     * ⇒ **202 + 实际状态名**（受理 ≠ 完成，终态靠轮询）。`p_actor` 只从 Sa-Token 会话取，
     * ⛔ 请求体/模型输出。
     */
    @Operation(summary = "协作式取消（受控过程 ops_request_cancel；202=受理≠完成）")
    @RequestMapping(value = "/diagnoses/{runId}/cancel", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<CommonResult<Map<String, Object>>> cancel(@PathVariable("runId") Long runId) {
        String actor = "admin:" + StpUtil.getLoginIdAsString();
        try (Connection c = dataSource.getConnection();
             CallableStatement cs = c.prepareCall("{CALL ops_request_cancel(?, ?)}")) {
            cs.setLong(1, runId);
            cs.setString(2, actor);
            cs.execute();
            ResultSet rs = cs.getResultSet();
            while (rs == null && cs.getMoreResults()) {
                rs = cs.getResultSet(); // 驱动可能先回 update count ⇒ 往后翻到过程末尾那条 SELECT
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
                // WO-4：受理 202 带 Location（终态靠 GET 轮询）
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
     * 取消过程返回**未登记结果码**时的消息（{@code CALL ops_request_cancel} 的 fallthrough 支；
     * 已知六码在上面各支已拦截，走到这里的都是过程契约外的新码/缺码）。
     *
     * <p>🔴 待修债修复（{@code docs/api/error-codes.md} 第 9 行 / 04 §H-3：**族名不再顶在专名之前**）：
     * 过程的结果码就是语义码 ⇒ **顶头**。前端「按 {@code [:：]} 切、第一 token = 机器码」的规则
     * 由此对全族一致成立，⛔ 不再需要为 WRITE_FAILED 族开「取第二个位置」的特例
     * （那条特例正是「一码两义」的同族债）。结果码缺失（null/空）时没有专名可用 ⇒ 回退族码
     * {@code WRITE_FAILED}（第一 token 规则仍成立）；冒号保留全角，与既有一致
     * （清单已写「全角/半角两种都算」，⛔ 不作为判据）。
     */
    static String cancelUnmappedResultMessage(String resultCode, String reason) {
        String head = (resultCode == null || resultCode.isEmpty()) ? "WRITE_FAILED" : resultCode;
        String detail = (reason == null || reason.isEmpty())
                ? "ops_request_cancel 返回未登记结果" : reason;
        return head + "：" + detail;
    }

    // ------------------------------------------------------------------ POST SSE 票

    /**
     * 诊断 SSE 的一次性短期票（04 §A3:66；卡 M7 步骤 4）：body 无、路径只有 {@code runId}。
     *
     * <p>🔴 签发端**仍然只有 portal 一处**（Java 侧不读 {@code ticket-secret}，见
     * {@code PortalAiTicketClient} 的注释）⇒ 本口只做三件事：① 证明 run 真的存在（不存在 ⇒ 404，
     * ⛔ 给任意 id 签票）；② 从 Sa-Token 会话取 adminId 转调内部换票口，TTL 按契约收窄到 60 s；
     * ③ 把 portal 的 {@code ticket/expiresIn} 翻成 04 的 {@code {ticket, expires_in}}。
     * 拿不到票（portal 不可用 / 回非 200 / 缺 ticket）⇒ 503 {@code OPS_TICKET_UNAVAILABLE}，
     * ⛔ 把异常 500 抛给前端、⛔ 下发一枚空票。
     *
     * <p>⚠️ 口径（deviation，已记 {@code AUTOPILOT_STATE}）：票<b>不绑定 runId</b> —— portal 换票形状里
     * 没有 run 维度，mall-ai 只验票的有效性（一次性/60 s/二次连接拒绝的判据在 M7 步骤 4 的前端 spec）；
     * 「一次性」的后端承重点本批未新增（既有 verify 不消费票，消费会打断 AI 对话的同票多口复用）。
     */
    @Operation(summary = "签发诊断 SSE 短期票（60 s；仅有效 run）")
    @RequestMapping(value = "/diagnosis-tickets/{runId}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> diagnosisTicket(@PathVariable("runId") String runId) {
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

    // ------------------------------------------------------------------ 组装与工具

    /** 一次取全 run 事件（seq 升序），交给各视图按需组装——读时视图的唯一源。 */
    private List<Map<String, Object>> events(Connection c, long runId) throws SQLException {
        return jdbcQuery(c, "SELECT seq, event_type, agent_id, task_id, payload, create_time"
                + " FROM ops_diagnosis_event WHERE run_id = ? ORDER BY seq", runId);
    }

    /** /agents 的组装体：started 建立、handoff 补 objective、tool/evidence 计数、completed/failed 定终态。 */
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

    /** DATETIME 列的裸 JDBC 取值：Connector/J 8 的 getObject 回 LocalDateTime（⛔ 不是 Timestamp）。 */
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

    // ------------------------------------------------------------------ 裸 JDBC 工具（形制照 OpsIncidentController）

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

    private Map<String, Object> jdbcOne(Connection c, String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = jdbcQuery(c, sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
