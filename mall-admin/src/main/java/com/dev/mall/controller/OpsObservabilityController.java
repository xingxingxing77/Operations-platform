package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.component.LogStore;
import com.dev.mall.component.TraceStore;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 可观测读面（L1b/L1c/L1d/L1e/L1f）：订单唯一解析、业务阶段时间线、消息逐次尝试、中间件观察快照、
 * 订单关联 trace 与单条 trace 的 span、集中日志只读查询。
 *
 * <p>与 {@link OpsTraceController} 的分工：那是旧版订单时间线（history/returns/incidents/executions 四段）；
 * 本控制器读的是补课线的新事实表，形状按 `plan1/补课线/L1-交易链路监控.md` §10 的草案。
 * 两个口并存，⛔ 本类不改旧口的历史语义。
 *
 * <p>统一信封：{@code data} 内含 {@code schema_version / generated_at / partial / errors / next_cursor}
 * 与各口自己的主字段。列表上限 100，⛔ 不突破既有分页上界。
 *
 * <p>order_sn 不是唯一键：命中多条返回 409 + 候选列表，⛔ 取最新一条掩盖歧义。
 * 解析到唯一 order_id 之后，其余口的查询一律按主键。
 *
 * <p>整类受 {@code mall.ops.enabled} 控制；{@code /ops/**} 在 admin 登录校验范围内。
 */
@Controller
@Hidden
@Tag(name = "OpsObservabilityController", description = "MallOps 可观测读面（事实/消息/观察/trace/logs）")
@RequestMapping("/ops/observability")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsObservabilityController {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpsObservabilityController.class);
    private static final int MAX_LIMIT = 100;
    private static final String SCHEMA_VERSION = "v1";
    private static final Pattern TRACE_ID_PATTERN = Pattern.compile("^[0-9a-f]{16}([0-9a-f]{16})?$");
    /** waterfall 的 trace_kind 白名单：与 ops_trace_span.trace_kind 枚举三值对齐（P5-1），新枚举两处同步。 */
    private static final Set<String> SPAN_KINDS = Set.of("ORDER", "AGENT_RUN", "REPAIR_PLAN");
    private static final String TRACE_LINK_COLUMNS = "source_trace_id, source_span_id, target_trace_id,"
            + " target_span_id, relation_type, source_event_id, object_type, object_id, order_id,"
            + " run_id, occurred_at, observed_at, source";

    @Autowired
    private DataSource dataSource;
    @Autowired
    private ObjectMapper objectMapper;
    /** 未配置 Zipkin 时返回 NOT_CONFIGURED（⛔ 编默认地址）；单测用反射替换。 */
    @Autowired
    private TraceStore traceStore;
    /** 未配置 ES 时返回 NOT_CONFIGURED（⛔ 编默认地址）；单测用反射替换。 */
    @Autowired(required = false)
    private LogStore logStore;

    /**
     * 订单唯一解析：{@code order_sn} → order_id。
     * 返回 {@code resolution=unique/ambiguous/not_found/pre_order}；歧义 409 并给出候选。
     */
    @Operation(summary = "订单唯一解析（order_sn 不唯一时返回 409 + 候选，不取最新）")
    @RequestMapping(value = "/orders/resolve", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> resolve(
            @RequestParam(value = "order_sn", required = false) String orderSn,
            @RequestParam(value = "object_type", required = false) String objectType,
            @RequestParam(value = "object_id", required = false) String objectId) {
        Map<String, Object> data = envelope();
        try {
            if (orderSn != null && !orderSn.isBlank()) {
                List<Map<String, Object>> candidates = candidatesByOrderSn(orderSn.trim());
                data.put("order_sn", orderSn.trim());
                data.put("candidates", candidates);
                if (candidates.isEmpty()) {
                    data.put("resolution", "not_found");
                    data.put("order_id", null);
                    data.put("mapped_order_ids", new ArrayList<>());
                    return CommonResult.failed(404L, "ORDER_NOT_FOUND", data);
                }
                if (candidates.size() > 1) {
                    data.put("resolution", "ambiguous");
                    data.put("order_id", null);
                    data.put("mapped_order_ids", ids(candidates));
                    return CommonResult.failed(409L, "ORDER_SN_AMBIGUOUS", data);
                }
                data.put("resolution", "unique");
                data.put("order_id", String.valueOf(candidates.get(0).get("order_id")));
                data.put("mapped_order_ids", ids(candidates));
                return CommonResult.success(data);
            }
            if (objectType != null && objectId != null && !objectId.isBlank()) {
                data.put("object_ref", objectRef(objectType, objectId.trim()));
                if ("order".equals(objectType)) {
                    List<Map<String, Object>> candidates = candidatesById(objectId.trim());
                    data.put("candidates", candidates);
                    data.put("resolution", candidates.isEmpty() ? "not_found" : "unique");
                    data.put("order_id", candidates.isEmpty() ? null : String.valueOf(candidates.get(0).get("order_id")));
                    data.put("mapped_order_ids", ids(candidates));
                    return candidates.isEmpty()
                            ? CommonResult.failed(404L, "ORDER_NOT_FOUND", data)
                            : CommonResult.success(data);
                }
                // 无订单阶段（下单前拒绝等）：不伪造 order_id，按 object_ref 打开对象级排查入口
                data.put("resolution", "pre_order");
                data.put("order_id", null);
                data.put("mapped_order_ids", new ArrayList<>());
                return CommonResult.success(data);
            }
            data.put("resolution", "not_found");
            data.put("order_id", null);
            data.put("mapped_order_ids", new ArrayList<>());
            return CommonResult.failed(400L, "ORDER_REF_REQUIRED", data);
        } catch (SQLException e) {
            LOGGER.error("resolve 读取失败", e);
            data.put("partial", true);
            data.put("errors", List.of(sourceError("mysql", "READ_FAILED", false)));
            return CommonResult.failed(503L, "OBSERVABILITY_READ_FAILED", data);
        }
    }

    /**
     * 订单阶段时间线：读 {@code ops_trade_fact}，按发生时刻稳定排序并计算阶段耗时。
     * 耗时 = 下一阶段发生时刻 - 本阶段发生时刻；缺任一端或倒挂 ⇒ null，并把倒挂标 {@code clock_anomaly=true}。
     */
    @Operation(summary = "业务阶段时间线（事实表；缺端/倒挂不补零）")
    @RequestMapping(value = "/orders/{orderId}/timeline", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> timeline(
            @PathVariable("orderId") long orderId,
            @RequestParam(value = "flow_kind", required = false) String flowKind,
            @RequestParam(value = "limit", required = false, defaultValue = "100") int limit) {
        Map<String, Object> data = envelope();
        try {
            StringBuilder sql = new StringBuilder(
                    "SELECT stage_code, stage_version, flow_kind, object_type, object_id, order_id, order_sn,"
                            + " correlation_id, state, occurred_at, observed_at, committed_at, source_clock,"
                            + " source, source_event_id, trace_id, payload_redacted"
                            + " FROM ops_trade_fact WHERE order_id = ?");
            List<Object> args = new ArrayList<>();
            args.add(orderId);
            if (flowKind != null && !flowKind.isBlank()) {
                sql.append(" AND flow_kind = ?");
                args.add(flowKind.trim());
            }
            // 按事实被记录的顺序排（observed_at）；⛔ 按 occurred_at 排会把时钟倒挂抹平，
            // 那样 withDurations 永远看不到 anomaly —— 倒挂必须在输出里可见。
            sql.append(" ORDER BY observed_at ASC, id ASC LIMIT ?");
            args.add(clamp(limit));
            List<Map<String, Object>> rows = query(sql.toString(), args.toArray());
            data.put("order_id", String.valueOf(orderId));
            data.put("flow_kind", flowKind == null || flowKind.isBlank() ? "all" : flowKind.trim());
            data.put("stages", withDurations(rows));
            data.put("partial", false);
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("timeline 读取失败 orderId={}", orderId, e);
            return readFailed(orderId, e);
        }
    }

    /** 消息逐次尝试：一次尝试一行，⛔ 用聚合计数推造成功。 */
    @Operation(summary = "消息逐次尝试证据（L1d）")
    @RequestMapping(value = "/messages", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> messages(
            @RequestParam(value = "order_id", required = false) Long orderId,
            @RequestParam(value = "message_id", required = false) String messageId,
            @RequestParam(value = "limit", required = false, defaultValue = "100") int limit) {
        Map<String, Object> data = envelope();
        if (orderId == null && (messageId == null || messageId.isBlank())) {
            return CommonResult.failed(400L, "ORDER_ID_OR_MESSAGE_ID_REQUIRED", data);
        }
        try {
            StringBuilder sql = new StringBuilder(
                    "SELECT message_id, business_key, event_type, stage, publish_attempt_id,"
                            + " delivery_attempt_id, parent_attempt_id, queue_name, exchange_name,"
                            + " routing_key, redelivered, order_id, correlation_id, trace_id, state,"
                            + " reason, occurred_at, observed_at, source, payload_redacted"
                            + " FROM ops_message_attempt WHERE 1=1");
            List<Object> args = new ArrayList<>();
            if (orderId != null) {
                sql.append(" AND order_id = ?");
                args.add(orderId);
            }
            if (messageId != null && !messageId.isBlank()) {
                sql.append(" AND message_id = ?");
                args.add(messageId.trim());
            }
            sql.append(" ORDER BY occurred_at ASC, id ASC LIMIT ?");
            args.add(clamp(limit));
            data.put("order_id", orderId == null ? null : String.valueOf(orderId));
            data.put("items", query(sql.toString(), args.toArray()));
            data.put("partial", false);
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("messages 读取失败 orderId={}", orderId, e);
            return readFailed(orderId, e);
        }
    }

    /** 中间件观察快照：unknown/not_configured/unavailable 与真实零值分开返回（由 completeness/error_code 承载）。 */
    @Operation(summary = "中间件只读观察快照（L1f）")
    @RequestMapping(value = "/observations", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> observations(
            @RequestParam(value = "source", required = false) String source,
            @RequestParam(value = "order_id", required = false) Long orderId,
            @RequestParam(value = "limit", required = false, defaultValue = "100") int limit) {
        Map<String, Object> data = envelope();
        try {
            StringBuilder sql = new StringBuilder(
                    "SELECT observation_id, source, object_type, object_id, order_id, observed_at,"
                            + " freshness_seconds, completeness, error_code, error_message, metrics,"
                            + " collector_version FROM ops_observation_snapshot WHERE 1=1");
            List<Object> args = new ArrayList<>();
            if (source != null && !source.isBlank()) {
                sql.append(" AND source = ?");
                args.add(source.trim());
            }
            if (orderId != null) {
                sql.append(" AND order_id = ?");
                args.add(orderId);
            }
            sql.append(" ORDER BY observed_at DESC, id DESC LIMIT ?");
            args.add(clamp(limit));
            data.put("items", query(sql.toString(), args.toArray()));
            data.put("partial", false);
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("observations 读取失败 source={}", source, e);
            return readFailed(orderId, e);
        }
    }

    /**
     * 集中日志只读查询（L1e）：至少一个关联标识；只回脱敏白名单字段。
     * 未配置/索引不存在/无权限/存储不可用分档，⛔ 折成「没有日志」。
     */
    @Operation(summary = "集中日志查询（L1e；至少一个关联标识）")
    @RequestMapping(value = "/logs", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> logs(
            @RequestParam(value = "order_id", required = false) String orderId,
            @RequestParam(value = "object_type", required = false) String objectType,
            @RequestParam(value = "object_id", required = false) String objectId,
            @RequestParam(value = "correlation_id", required = false) String correlationId,
            @RequestParam(value = "run_id", required = false) String runId,
            @RequestParam(value = "trace_id", required = false) String traceId,
            @RequestParam(value = "level", required = false) String level,
            @RequestParam(value = "service", required = false) String service,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "limit", required = false, defaultValue = "50") int limit) {
        Map<String, Object> data = envelope();
        boolean objectIncomplete = (blank(objectType) != blank(objectId));
        if (objectIncomplete) {
            return CommonResult.failed(400L, "OBJECT_REF_INCOMPLETE", data);
        }
        String objectRef = blank(objectType) ? null : objectType.trim() + ":" + objectId.trim();
        if (blank(orderId) && blank(objectRef) && blank(correlationId)
                && blank(runId) && blank(traceId)) {
            return CommonResult.failed(400L, "LOG_QUERY_REQUIRES_IDENTIFIER", data);
        }
        if (!blank(traceId) && !TRACE_ID_PATTERN.matcher(traceId.trim()).matches()) {
            return CommonResult.failed(400L, "TRACE_ID_INVALID", data);
        }
        Instant fromInstant = blank(from) ? null : parseInstant(from);
        Instant toInstant = blank(to) ? null : parseInstant(to);
        if ((!blank(from) && fromInstant == null) || (!blank(to) && toInstant == null)) {
            return CommonResult.failed(400L, "LOG_TIME_INVALID", data);
        }
        if (fromInstant != null && toInstant != null && fromInstant.isAfter(toInstant)) {
            return CommonResult.failed(400L, "LOG_TIME_RANGE_INVALID", data);
        }
        LogStore.LogQuery query = new LogStore.LogQuery(
                trimToNull(orderId), objectRef, trimToNull(correlationId), trimToNull(runId),
                trimToNull(traceId), trimToNull(level), trimToNull(service),
                fromInstant == null ? null : fromInstant.toString(),
                toInstant == null ? null : toInstant.toString(), clamp(limit));
        LogStore.LogFetch fetch = logStore == null
                ? LogStore.LogFetch.failure(LogStore.Status.NOT_CONFIGURED, "LOG_STORE_NOT_CONFIGURED")
                : logStore.query(query);
        data.put("items", fetch.items());
        data.put("total", fetch.total());
        data.put("availability", logAvailabilityOf(fetch.status()));
        data.put("sampling_rate", null);
        data.put("expires_at", null);
        data.put("error_code", fetch.errorCode());
        if (!fetch.ok()) {
            markPartial(data, "elasticsearch", fetch.errorCode(),
                    fetch.status() == LogStore.Status.UNAVAILABLE);
        }
        return CommonResult.success(data);
    }

    private static String logAvailabilityOf(LogStore.Status status) {
        return switch (status) {
            case OK -> "ok";
            case NOT_FOUND -> "not_found";
            case NOT_CONFIGURED -> "not_configured";
            case UNAVAILABLE -> "unavailable";
        };
    }

    private static Instant parseInstant(String raw) {
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException ignored) {
            try {
                return OffsetDateTime.parse(raw.trim()).toInstant();
            } catch (DateTimeParseException ignoredToo) {
                return null;
            }
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String trimToNull(String value) {
        return blank(value) ? null : value.trim();
    }

    /**
     * 订单关联的多条 trace（L1c）：读 `ops_trace_link`，再按 trace_id 向 Zipkin 取摘要。
     * 存储未配置/不可用/未命中都单独标记（availability + errors），⛔ 折成「没有 trace」。
     */
    @Operation(summary = "订单关联 trace（L1c；存储不可用单独标记）")
    @RequestMapping(value = "/orders/{orderId}/traces", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> orderTraces(
            @PathVariable("orderId") String orderId,
            @RequestParam(value = "run_id", required = false) Long runId,
            @RequestParam(value = "limit", required = false, defaultValue = "20") int limit) {
        Map<String, Object> data = envelope();
        long id;
        try {
            id = Long.parseLong(orderId);
            if (id <= 0) {
                throw new NumberFormatException("non-positive");
            }
        } catch (NumberFormatException e) {
            data.put("order_id", orderId);
            data.put("links", new ArrayList<>());
            data.put("traces", new ArrayList<>());
            return CommonResult.failed(400L, "ORDER_ID_INVALID", data);
        }
        List<Map<String, Object>> links;
        try {
            StringBuilder sql = new StringBuilder("SELECT ").append(TRACE_LINK_COLUMNS)
                    .append(" FROM ops_trace_link WHERE order_id = ?");
            List<Object> args = new ArrayList<>();
            args.add(id);
            if (runId != null) {
                sql.append(" AND run_id = ?");
                args.add(runId);
            }
            sql.append(" ORDER BY observed_at DESC, id DESC LIMIT ?");
            args.add(clamp(limit));
            links = query(sql.toString(), args.toArray());
        } catch (SQLException e) {
            LOGGER.error("orderTraces 读取链路关联失败 orderId={}", id, e);
            data.put("order_id", String.valueOf(id));
            data.put("link_count", 0);
            data.put("links", new ArrayList<>());
            data.put("traces", new ArrayList<>());
            markPartial(data, "mysql", "TRACE_LINK_READ_FAILED", true);
            return CommonResult.success(data);
        }
        data.put("order_id", String.valueOf(id));
        data.put("link_count", links.size());
        data.put("links", links);
        data.put("traces", traceSummaries(links, data));
        return CommonResult.success(data);
    }

    /**
     * 单条 trace 的 span 与关联（L1c）。`completeness` 分 complete/partial/not_found/
     * not_configured/unavailable；⛔ 用空 span 列表冒充「这条 trace 没有调用」。
     */
    @Operation(summary = "单条 trace 的 span 与关联（L1c；completeness 分档）")
    @RequestMapping(value = "/traces/{traceId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> traceDetail(@PathVariable("traceId") String traceId) {
        Map<String, Object> data = envelope();
        if (traceId == null || !TRACE_ID_PATTERN.matcher(traceId).matches()) {
            data.put("trace_id", traceId);
            data.put("spans", new ArrayList<>());
            data.put("links", new ArrayList<>());
            return CommonResult.failed(400L, "TRACE_ID_INVALID", data);
        }
        List<Map<String, Object>> links = new ArrayList<>();
        try {
            links = query("SELECT " + TRACE_LINK_COLUMNS + " FROM ops_trace_link"
                    + " WHERE source_trace_id = ? OR target_trace_id = ?"
                    + " ORDER BY observed_at DESC, id DESC LIMIT ?", traceId, traceId, 50);
        } catch (SQLException e) {
            LOGGER.warn("traceDetail 读取链路关联失败 traceId={}", traceId, e);
            markPartial(data, "mysql", "TRACE_LINK_READ_FAILED", true);
        }
        TraceStore.TraceFetch fetch = fetchTrace(traceId);
        data.put("trace_id", traceId);
        data.put("completeness", completenessOf(fetch));
        data.put("spans", fetch.spans());
        data.put("span_count", fetch.spans().size());
        data.put("truncated", fetch.truncated());
        data.put("error_code", fetch.errorCode());
        data.put("links", links);
        data.put("expires_at", null);
        if (!fetch.ok()) {
            markPartial(data, "zipkin", fetch.errorCode(), fetch.status() == TraceStore.Status.UNAVAILABLE);
        }
        return CommonResult.success(data);
    }

    /**
     * Trace span 瀑布（P5-2）：{@code ops_trace_span} 派生行按 span_index 纵序输出。
     *
     * <p>耗时在 Java 侧算（end−start，秒；任一端 NULL 即 null——PENDING/缺段不许编 0）；
     * 无派生行的 trace 返回 404 TRACE_NOT_FOUND，⛔ 不回空列表假装"查到了但为空"（那会让前端
     * 分不清"派生器没跑过"和"真没有"）。
     */
    @Operation(summary = "trace span 瀑布（kind=ORDER/AGENT_RUN/REPAIR_PLAN；无派生行 404，⛔ 不造假耗时）")
    @RequestMapping(value = "/trace-spans/{kind}/{traceId}/waterfall", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> traceSpanWaterfall(@PathVariable("kind") String kind,
                                                                @PathVariable("traceId") String traceId) {
        Map<String, Object> data = envelope();
        String normalized = normalizeSpanKind(kind);
        if (normalized == null) {
            return CommonResult.failed(400L, "SPAN_KIND_INVALID", data);
        }
        List<Map<String, Object>> rows;
        try {
            rows = query("SELECT span_name, span_index, parent_span_id, start_time, end_time, status,"
                    + " source_ref, derived_at FROM ops_trace_span"
                    + " WHERE trace_kind = ? AND trace_id = ? ORDER BY span_index ASC, id ASC",
                    normalized, traceId);
        } catch (SQLException e) {
            LOGGER.warn("traceSpanWaterfall 读取 span 失败 kind={} traceId={}", normalized, traceId, e);
            markPartial(data, "mysql", "SPAN_READ_FAILED", true);
            return CommonResult.failed(500L, "SPAN_READ_FAILED", data);
        }
        if (rows.isEmpty()) {
            data.put("trace_kind", normalized);
            data.put("trace_id", traceId);
            data.put("spans", new ArrayList<>());
            return CommonResult.failed(404L, "TRACE_NOT_FOUND", data);
        }
        data.put("trace_kind", normalized);
        data.put("trace_id", traceId);
        data.put("spans", shapeWaterfall(rows));
        data.put("status_summary", statusSummary(rows));
        return CommonResult.success(data);
    }

    /** kind 白名单归一（大小写不敏感）；不在表内返回 null（调用方 400）。 */
    static String normalizeSpanKind(String kind) {
        if (kind == null) {
            return null;
        }
        String normalized = kind.trim().toUpperCase();
        return SPAN_KINDS.contains(normalized) ? normalized : null;
    }

    /** 瀑布行整形：追加 duration_seconds（end−start 秒，任一端 NULL ⇒ null），其余逐字段透传。 */
    static List<Map<String, Object>> shapeWaterfall(List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> span = new LinkedHashMap<>();
            span.put("span_name", row.get("span_name"));
            span.put("span_index", row.get("span_index"));
            span.put("parent_span_id", row.get("parent_span_id"));
            span.put("start_time", row.get("start_time"));
            span.put("end_time", row.get("end_time"));
            span.put("duration_seconds", durationSeconds(row.get("start_time"), row.get("end_time")));
            span.put("status", row.get("status"));
            span.put("source_ref", row.get("source_ref"));
            span.put("derived_at", row.get("derived_at"));
            out.add(span);
        }
        return out;
    }

    /** 按状态计数（PENDING/OK/SKIPPED/MISSING/FAILED 只出现非零键）。 */
    static Map<String, Integer> statusSummary(List<Map<String, Object>> rows) {
        Map<String, Integer> summary = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String status = String.valueOf(row.get("status"));
            summary.merge(status, 1, Integer::sum);
        }
        return summary;
    }

    /** end−start 的秒数（BigDecimal 定标 3 位毫秒，无浮点尾数）；任一端 NULL 返回 null（缺段不编 0）。 */
    static BigDecimal durationSeconds(Object start, Object end) {
        Long from = epochMillis(start);
        Long to = epochMillis(end);
        return (from == null || to == null) ? null : BigDecimal.valueOf(to - from, 3);
    }

    /**
     * 时间值统一取毫秒：MySQL Connector/J 8 对 DATETIME 的 {@code getObject} 回 {@link LocalDateTime}
     * （TIMESTAMP 回 {@link Timestamp}），两型都接——instanceof 只认 Timestamp 会让 duration 恒 null
     * （OpsTraceSpanWaterfallIT 首跑现证）。认不出的型回 null（不猜）。
     */
    private static Long epochMillis(Object value) {
        if (value instanceof Timestamp ts) {
            return ts.getTime();
        }
        if (value instanceof java.time.LocalDateTime ldt) {
            return Timestamp.valueOf(ldt).getTime();
        }
        if (value instanceof java.time.OffsetDateTime odt) {
            return odt.toInstant().toEpochMilli();
        }
        return null;
    }

    private List<Map<String, Object>> traceSummaries(List<Map<String, Object>> links, Map<String, Object> data) {
        Map<String, Set<String>> roles = new LinkedHashMap<>();
        for (Map<String, Object> link : links) {
            addTraceRole(roles, link.get("source_trace_id"), "source");
            addTraceRole(roles, link.get("target_trace_id"), "target");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : roles.entrySet()) {
            out.add(traceView(entry.getKey(), entry.getValue(), data));
        }
        return out;
    }

    private static void addTraceRole(Map<String, Set<String>> roles, Object traceId, String role) {
        if (traceId == null || String.valueOf(traceId).isBlank()) {
            return;
        }
        roles.computeIfAbsent(String.valueOf(traceId), key -> new LinkedHashSet<>()).add(role);
    }

    private Map<String, Object> traceView(String traceId, Set<String> roles, Map<String, Object> data) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("trace_id", traceId);
        row.put("roles", new ArrayList<>(roles));
        TraceStore.TraceFetch fetch = fetchTrace(traceId);
        row.put("availability", availabilityOf(fetch.status()));
        row.put("span_count", fetch.spans().size());
        row.put("truncated", fetch.truncated());
        row.put("error_code", fetch.errorCode());
        if (!fetch.ok()) {
            row.put("start_at", null);
            row.put("duration_us", null);
            row.put("services", new ArrayList<>());
            markPartial(data, "zipkin", fetch.errorCode(), fetch.status() == TraceStore.Status.UNAVAILABLE);
            return row;
        }
        long minMicros = Long.MAX_VALUE;
        long maxMicros = Long.MIN_VALUE;
        Set<String> services = new LinkedHashSet<>();
        for (TraceStore.SpanView span : fetch.spans()) {
            services.add(span.service());
            if (span.start_at() == null) {
                continue;
            }
            try {
                Instant start = Instant.parse(span.start_at());
                long micros = start.getEpochSecond() * 1_000_000L + start.getNano() / 1_000L;
                minMicros = Math.min(minMicros, micros);
                maxMicros = Math.max(maxMicros, micros + span.duration_us());
            } catch (Exception ignored) {
                // 单个 span 时间戳不可解析不拖垮整条 trace；该 span 仍按原样返回
            }
        }
        row.put("start_at", minMicros == Long.MAX_VALUE
                ? null
                : Instant.ofEpochSecond(minMicros / 1_000_000L, (minMicros % 1_000_000L) * 1_000L).toString());
        row.put("duration_us", minMicros == Long.MAX_VALUE || maxMicros < minMicros ? null : maxMicros - minMicros);
        row.put("services", new ArrayList<>(services));
        return row;
    }

    private TraceStore.TraceFetch fetchTrace(String traceId) {
        if (traceStore == null) {
            return TraceStore.TraceFetch.failure(TraceStore.Status.NOT_CONFIGURED, "ZIPKIN_NOT_CONFIGURED");
        }
        return traceStore.fetch(traceId);
    }

    private static String availabilityOf(TraceStore.Status status) {
        return switch (status) {
            case OK -> "ok";
            case NOT_FOUND -> "not_found";
            case NOT_CONFIGURED -> "not_configured";
            case INVALID -> "invalid";
            case UNAVAILABLE -> "unavailable";
        };
    }

    private static String completenessOf(TraceStore.TraceFetch fetch) {
        if (fetch.status() != TraceStore.Status.OK) {
            return availabilityOf(fetch.status());
        }
        return fetch.truncated() ? "partial" : "complete";
    }

    @SuppressWarnings("unchecked")
    private static void markPartial(Map<String, Object> data, String source, String code, boolean retryable) {
        data.put("partial", true);
        Object errors = data.get("errors");
        if (errors instanceof List<?>) {
            ((List<Map<String, Object>>) errors).add(sourceError(source, code, retryable));
        }
    }

    /** 给每行补 duration_seconds / clock_anomaly：缺端或倒挂都留 null，⛔ 补零或输出负耗时。 */
    private List<Map<String, Object>> withDurations(List<Map<String, Object>> rows) {
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            Timestamp current = asTimestamp(row.get("occurred_at"));
            Timestamp next = i + 1 < rows.size() ? asTimestamp(rows.get(i + 1).get("occurred_at")) : null;
            if (current == null || next == null) {
                row.put("duration_seconds", null);
                row.put("clock_anomaly", current != null && next != null && next.before(current));
                continue;
            }
            if (next.before(current)) {
                row.put("duration_seconds", null);
                row.put("clock_anomaly", true);
            } else {
                row.put("duration_seconds", (next.getTime() - current.getTime()) / 1000.0);
                row.put("clock_anomaly", false);
            }
        }
        return rows;
    }

    private CommonResult<Map<String, Object>> readFailed(Long orderId, SQLException e) {
        Map<String, Object> data = envelope();
        data.put("order_id", orderId == null ? null : String.valueOf(orderId));
        data.put("partial", true);
        data.put("items", new ArrayList<>());
        data.put("stages", new ArrayList<>());
        data.put("errors", List.of(sourceError("mysql", "READ_FAILED", false)));
        return CommonResult.failed(503L, "OBSERVABILITY_READ_FAILED", data);
    }

    private Map<String, Object> envelope() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("schema_version", SCHEMA_VERSION);
        data.put("generated_at", DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        data.put("partial", false);
        data.put("errors", new ArrayList<>());
        data.put("next_cursor", null);
        return data;
    }

    private static Map<String, Object> sourceError(String source, String code, boolean retryable) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("source", source);
        error.put("code", code);
        error.put("retryable", retryable);
        return error;
    }

    private List<Map<String, Object>> candidatesByOrderSn(String orderSn) throws SQLException {
        return query("SELECT id AS order_id, order_sn, create_time FROM oms_order"
                + " WHERE order_sn = ? ORDER BY id ASC LIMIT 20", orderSn);
    }

    private List<Map<String, Object>> candidatesById(String orderId) throws SQLException {
        long id;
        try {
            id = Long.parseLong(orderId);
        } catch (NumberFormatException e) {
            return new ArrayList<>();
        }
        return query("SELECT id AS order_id, order_sn, create_time FROM oms_order"
                + " WHERE id = ? LIMIT 1", id);
    }

    private static List<String> ids(List<Map<String, Object>> candidates) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> candidate : candidates) {
            Object id = candidate.get("order_id");
            if (id != null) {
                out.add(String.valueOf(id));
            }
        }
        return out;
    }

    private static Map<String, Object> objectRef(String type, String id) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("type", type);
        ref.put("id", id);
        return ref;
    }

    private static int clamp(int limit) {
        if (limit < 1) {
            return 1;
        }
        return Math.min(limit, MAX_LIMIT);
    }

    /** Connector/J 8 对 DATETIME 常返回 LocalDateTime；两种形状都要能算耗时。 */
    private static Timestamp asTimestamp(Object value) {
        if (value instanceof Timestamp timestamp) {
            return timestamp;
        }
        if (value instanceof java.time.LocalDateTime local) {
            return Timestamp.valueOf(local);
        }
        if (value instanceof java.time.OffsetDateTime offset) {
            return Timestamp.from(offset.toInstant());
        }
        return null;
    }

    /** 只读查询：值一律占位符；JSON 列解析成对象，解析失败原样返回字符串（⛔ 静默丢字段）。 */
    private List<Map<String, Object>> query(String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = statement.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                int columns = meta.getColumnCount();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= columns; i++) {
                        String label = meta.getColumnLabel(i);
                        Object value = rs.getObject(i);
                        if (value instanceof String
                                && "JSON".equalsIgnoreCase(meta.getColumnTypeName(i))) {
                            row.put(label, parseJson((String) value));
                        } else {
                            row.put(label, value);
                        }
                    }
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    private Object parseJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(raw, Object.class);
        } catch (Exception e) {
            return raw;
        }
    }
}
