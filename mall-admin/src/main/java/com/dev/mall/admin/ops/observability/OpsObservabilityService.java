package com.dev.mall.admin.ops.observability;

import com.dev.mall.admin.ops.common.OpsViewNormals;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.observability.LogStore;
import com.dev.mall.admin.shared.observability.TraceStore;
import com.dev.mall.admin.shared.observability.TraceWindowStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 可观测读面的业务层（F-P3-1 从 {@code OpsObservabilityController} 原样搬出）。
 *
 * <p>职责：参数校验、响应信封、错误分档、Zipkin/ES 两个外部读口的调用与整形。
 * SQL 在 {@link OpsObservabilityRepository}；接口类只做转交。响应形状、错误码、日志文案与拆分前逐字一致。
 */
@Service
public class OpsObservabilityService {

    private static final Logger LOGGER = LoggerFactory.getLogger("com.dev.mall.admin.ops.observability.OpsObservabilityController");
    private static final String SCHEMA_VERSION = "v1";
    private static final Pattern TRACE_ID_PATTERN = Pattern.compile("^[0-9a-f]{16}([0-9a-f]{16})?$");
    private static final String DEFAULT_OBSERVABILITY_ENV = "dev";
    private static final int DEFAULT_SERVICE_MAP_TRACE_LIMIT = 2000;
    private static final int MAX_SERVICE_MAP_TRACE_LIMIT = 5000;
    private static final int DEFAULT_SERVICE_TRACES_LIMIT = 10;
    private static final int MAX_SERVICE_TRACES_LIMIT = 50;
    private static final Map<String, WindowSpec> OBSERVABILITY_WINDOWS = Map.of(
            "15m", new WindowSpec(15L * 60_000L, 60, 15),
            "1h", new WindowSpec(60L * 60_000L, 300, 12),
            "6h", new WindowSpec(6L * 60L * 60_000L, 900, 24),
            "24h", new WindowSpec(24L * 60L * 60_000L, 3600, 24));

    private final OpsObservabilityRepository repository;
    /** 未配置 Zipkin 时返回 NOT_CONFIGURED（⛔ 编默认地址）；单测传替身。 */
    private final TraceStore traceStore;
    /** 未配置 ES 时返回 NOT_CONFIGURED（⛔ 编默认地址）；单测传替身。 */
    private final LogStore logStore;
    /** 服务级拓扑读口的当前环境名（T-P1）；v1 只有一个真实环境，⛔ 编造多环境数据。 */
    private final String observabilityEnv;
    /** 服务级拓扑/指标单轮最多扫描的 trace 数（1~5000 夹取）；达到上限 truncated=true。 */
    private final int serviceMapTraceLimit;
    /** 服务级拓扑/指标的时间锚点；缺省系统 UTC，单测注入固定时钟以便确定性分桶。 */
    private Clock clock = Clock.systemUTC();

    public OpsObservabilityService(OpsObservabilityRepository repository, TraceStore traceStore, LogStore logStore) {
        this(repository, traceStore, logStore, DEFAULT_OBSERVABILITY_ENV, DEFAULT_SERVICE_MAP_TRACE_LIMIT);
    }

    @Autowired
    public OpsObservabilityService(OpsObservabilityRepository repository, TraceStore traceStore, LogStore logStore,
                                   @Value("${mall.ops.observability.env:dev}") String observabilityEnv,
                                   @Value("${mall.ops.observability.service-map.trace-limit:2000}")
                                   int serviceMapTraceLimit) {
        this.repository = repository;
        this.traceStore = traceStore;
        this.logStore = logStore;
        String env = observabilityEnv == null ? "" : observabilityEnv.trim();
        this.observabilityEnv = env.isEmpty() ? DEFAULT_OBSERVABILITY_ENV : env;
        int limit = serviceMapTraceLimit <= 0 ? DEFAULT_SERVICE_MAP_TRACE_LIMIT : serviceMapTraceLimit;
        this.serviceMapTraceLimit = Math.min(limit, MAX_SERVICE_MAP_TRACE_LIMIT);
    }

    /**
     * 订单唯一解析：{@code order_sn} → order_id。
     * 返回 {@code resolution=unique/ambiguous/not_found/pre_order}；歧义 409 并给出候选。
     */
    public CommonResult<Map<String, Object>> resolve(String orderSn, String objectType, String objectId) {
        Map<String, Object> data = envelope();
        try {
            if (orderSn != null && !orderSn.isBlank()) {
                List<Map<String, Object>> candidates = repository.candidatesByOrderSn(orderSn.trim());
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
                    List<Map<String, Object>> candidates = repository.candidatesById(objectId.trim());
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
    public CommonResult<Map<String, Object>> timeline(long orderId, String flowKind, int limit) {
        Map<String, Object> data = envelope();
        try {
            List<Map<String, Object>> rows = repository.timelineFacts(orderId, flowKind, limit);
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
    public CommonResult<Map<String, Object>> messages(Long orderId, String messageId, int limit) {
        Map<String, Object> data = envelope();
        if (orderId == null && (messageId == null || messageId.isBlank())) {
            return CommonResult.failed(400L, "ORDER_ID_OR_MESSAGE_ID_REQUIRED", data);
        }
        try {
            data.put("order_id", orderId == null ? null : String.valueOf(orderId));
            data.put("items", repository.messageAttempts(orderId, messageId, limit));
            data.put("partial", false);
            return CommonResult.success(data);
        } catch (SQLException e) {
            LOGGER.error("messages 读取失败 orderId={}", orderId, e);
            return readFailed(orderId, e);
        }
    }

    /** 中间件观察快照：unknown/not_configured/unavailable 与真实零值分开返回（由 completeness/error_code 承载）。 */
    public CommonResult<Map<String, Object>> observations(String source, Long orderId, int limit) {
        Map<String, Object> data = envelope();
        try {
            data.put("items", repository.observationSnapshots(source, orderId, limit));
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
    public CommonResult<Map<String, Object>> logs(String orderId, String objectType, String objectId,
                                                  String correlationId, String runId, String traceId,
                                                  String level, String service, String from, String to, int limit) {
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
                toInstant == null ? null : toInstant.toString(), OpsObservabilityRepository.clamp(limit));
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

    /**
     * 订单关联的多条 trace（L1c）：读 `ops_trace_link`，再按 trace_id 向 Zipkin 取摘要。
     * 存储未配置/不可用/未命中都单独标记（availability + errors），⛔ 折成「没有 trace」。
     */
    public CommonResult<Map<String, Object>> orderTraces(String orderId, Long runId, int limit) {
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
            links = repository.traceLinksByOrder(id, runId, limit);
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
    public CommonResult<Map<String, Object>> traceDetail(String traceId) {
        Map<String, Object> data = envelope();
        if (traceId == null || !TRACE_ID_PATTERN.matcher(traceId).matches()) {
            data.put("trace_id", traceId);
            data.put("spans", new ArrayList<>());
            data.put("links", new ArrayList<>());
            return CommonResult.failed(400L, "TRACE_ID_INVALID", data);
        }
        List<Map<String, Object>> links = new ArrayList<>();
        try {
            links = repository.traceLinksByTrace(traceId);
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
    public CommonResult<Map<String, Object>> traceSpanWaterfall(String kind, String traceId) {
        Map<String, Object> data = envelope();
        String normalized = OpsViewNormals.normalizeSpanKind(kind);
        if (normalized == null) {
            return CommonResult.failed(400L, "SPAN_KIND_INVALID", data);
        }
        List<Map<String, Object>> rows;
        try {
            rows = repository.traceSpans(normalized, traceId);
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
        data.put("spans", OpsViewNormals.shapeWaterfall(rows));
        data.put("status_summary", OpsViewNormals.statusSummary(rows));
        return CommonResult.success(data);
    }

    /**
     * 服务级拓扑（T-P1）：只输出 Zipkin 窗口内真实出现过的服务节点与同 trace 跨服务父子边。
     *
     * <p>窗口以服务端当前时刻为锚点（不用前端时间戳）；{@code env} 只接受当前配置环境。
     * Zipkin 未配置/超时/坏响应 ⇒ {@code partial=true + errors} 且空图（⛔ 用空图冒充「没有调用」）；
     * 任一上游失败都返回空图，不把半张图当完整拓扑。达到 trace 预算 ⇒ {@code coverage.truncated=true}、
     * {@code warnings} 含 {@code TRACE_LIMIT_REACHED}、{@code partial=true}（errors 为空，二者在 coverage/errors 区分）。
     */
    public CommonResult<Map<String, Object>> serviceMap(String windowRaw, String envRaw) {
        Map<String, Object> data = envelope();
        String window = blank(windowRaw) ? "15m" : windowRaw.trim();
        WindowSpec spec = OBSERVABILITY_WINDOWS.get(window);
        if (spec == null) {
            data.put("window", windowRaw);
            data.put("env", observabilityEnv);
            return CommonResult.failed(400L, "SERVICE_MAP_WINDOW_INVALID", data);
        }
        if (!blank(envRaw) && !envRaw.trim().equals(observabilityEnv)) {
            data.put("window", window);
            data.put("env", envRaw);
            return CommonResult.failed(400L, "SERVICE_MAP_ENV_INVALID", data);
        }
        data.put("window", window);
        data.put("env", observabilityEnv);
        data.put("source", "zipkin");
        data.put("nodes", new ArrayList<>());
        data.put("edges", new ArrayList<>());
        data.put("coverage", defaultServiceMapCoverage());

        if (!(traceStore instanceof TraceWindowStore windowStore)) {
            markPartial(data, "zipkin", "ZIPKIN_NOT_CONFIGURED", false);
            return CommonResult.success(data);
        }
        long endTsMillis = clock.millis();
        WindowScan scan = scanWindow(windowStore, endTsMillis, spec.windowMillis());
        if (scan.failed()) {
            markPartial(data, "zipkin", scan.failureCode(),
                    scan.failureStatus() == TraceStore.Status.UNAVAILABLE);
            return CommonResult.success(data);
        }
        ServiceMapAggregator.Result result =
                ServiceMapAggregator.aggregate(scan.traces(), serviceMapTraceLimit, scan.truncated());
        data.put("nodes", nodeMaps(result.nodes()));
        data.put("edges", edgeMaps(result.edges()));
        data.put("coverage", coverageMap(result.coverage()));
        if (result.coverage().truncated()) {
            data.put("partial", true);
        }
        return CommonResult.success(data);
    }

    /**
     * 按服务指标时序与依赖（T-P2）：固定桶序列 + 与 T-P1 同源的跨服务依赖。
     *
     * <p>{@code service} 必填（去空白后 1~64 字符）；{@code window} 四档缺省 15m；{@code step} 只接受窗口推导的固定步长。
     * 服务不在 Zipkin 服务列表且窗口内无 span ⇒ 404 {@code SERVICE_NOT_FOUND}；Zipkin 未配置/超时/坏响应
     * ⇒ 200 + {@code partial=true + errors} + 固定空桶（⛔ 假装 404 或补 0）。达到 trace 预算
     * ⇒ {@code coverage.truncated=true} + {@code TRACE_LIMIT_REACHED} + {@code partial=true}。
     */
    public CommonResult<Map<String, Object>> serviceMetrics(String serviceRaw, String windowRaw, String stepRaw) {
        Map<String, Object> data = envelope();
        String service = serviceRaw == null ? "" : serviceRaw.trim();
        if (service.isEmpty() || service.length() > 64) {
            data.put("service", serviceRaw);
            return CommonResult.failed(400L, "SERVICE_METRICS_SERVICE_INVALID", data);
        }
        String window = blank(windowRaw) ? "15m" : windowRaw.trim();
        WindowSpec spec = OBSERVABILITY_WINDOWS.get(window);
        if (spec == null) {
            data.put("service", service);
            data.put("window", windowRaw);
            return CommonResult.failed(400L, "SERVICE_METRICS_WINDOW_INVALID", data);
        }
        if (!blank(stepRaw)) {
            Integer requestedStep = parsePositiveInt(stepRaw.trim());
            if (requestedStep == null || requestedStep != spec.stepSeconds()) {
                data.put("service", service);
                data.put("window", window);
                data.put("step", stepRaw);
                return CommonResult.failed(400L, "SERVICE_METRICS_STEP_INVALID", data);
            }
        }
        int stepSeconds = spec.stepSeconds();
        data.put("service", service);
        data.put("window", window);
        data.put("env", observabilityEnv);
        data.put("step_seconds", stepSeconds);
        data.put("source", "zipkin");

        Instant windowEnd = Instant.ofEpochMilli(clock.millis());
        Instant windowStart = windowEnd.minusMillis(spec.windowMillis());
        data.put("coverage", metricsCoverageMap(serviceMapTraceLimit, 0, false, List.of()));
        data.put("series", emptyBucketMaps(windowStart, stepSeconds, spec.bucketCount()));
        data.put("others_series", emptyBucketMaps(windowStart, stepSeconds, spec.bucketCount()));
        data.put("dependencies", new ArrayList<>());

        if (!(traceStore instanceof TraceWindowStore windowStore)) {
            markPartial(data, "zipkin", "ZIPKIN_NOT_CONFIGURED", false);
            return CommonResult.success(data);
        }
        long endTsMillis = windowEnd.toEpochMilli();
        WindowScan scan = scanWindow(windowStore, endTsMillis, spec.windowMillis());
        if (scan.failed()) {
            markPartial(data, "zipkin", scan.failureCode(),
                    scan.failureStatus() == TraceStore.Status.UNAVAILABLE);
            return CommonResult.success(data);
        }
        List<TraceWindowStore.WindowTrace> traces = new ArrayList<>(scan.traces());
        boolean truncated = scan.truncated();
        boolean present = scan.services().contains(service) || containsServiceSpan(traces, service);
        if (!present) {
            TraceWindowStore.TraceWindowFetch probe = windowStore.tracesByService(
                    service, endTsMillis, spec.windowMillis(), serviceMapTraceLimit);
            if (probe == null) {
                markPartial(data, "zipkin", "ZIPKIN_UNAVAILABLE", true);
                return CommonResult.success(data);
            }
            if (!probe.ok()) {
                markPartial(data, "zipkin", probe.errorCode(),
                        probe.status() == TraceStore.Status.UNAVAILABLE);
                return CommonResult.success(data);
            }
            List<TraceWindowStore.WindowTrace> probeTraces = probe.traces();
            if (!containsServiceSpan(probeTraces, service)) {
                return CommonResult.failed(404L, "SERVICE_NOT_FOUND", data);
            }
            if (probe.truncated() || probeTraces.size() >= serviceMapTraceLimit) {
                truncated = true;
            }
            traces.addAll(probeTraces);
        }

        ServiceMetricsAggregator.Result metrics = ServiceMetricsAggregator.aggregate(
                traces, service, windowStart, windowEnd, stepSeconds, spec.bucketCount());
        List<String> warnings = new ArrayList<>();
        if (truncated) {
            warnings.add(ServiceMapAggregator.WARNING_TRACE_LIMIT_REACHED);
        }
        for (String warning : metrics.warnings()) {
            if (!warnings.contains(warning)) {
                warnings.add(warning);
            }
        }
        data.put("coverage", metricsCoverageMap(serviceMapTraceLimit, metrics.traces_scanned(), truncated, warnings));
        data.put("series", bucketMaps(metrics.series()));
        data.put("others_series", bucketMaps(metrics.others_series()));
        data.put("dependencies", dependencyMaps(metrics.dependencies()));
        if (truncated) {
            data.put("partial", true);
        }
        return CommonResult.success(data);
    }

    /**
     * 按服务最近样本链路（Z-P4）：只读返回该服务窗口内最近的链路摘要（链路 ID、入口操作、开始时间、耗时、是否出错）。
     *
     * <p>{@code service} 必填（去空白后 1~64 字符）；{@code window} 四档缺省 15m；{@code limit} 缺省 10、范围 1~50。
     * 复用与 service-map 相同的窗口口径、trace 预算、截断与脱敏规则；无数据（含服务不存在）⇒ 200 + {@code traces=[]}，
     * 不假装 404；Zipkin 未配置/超时/坏响应 ⇒ 200 + {@code partial=true + errors} + 空列表；达到 trace 预算
     * ⇒ {@code coverage.truncated=true} + {@code TRACE_LIMIT_REACHED} + {@code partial=true}。
     */
    public CommonResult<Map<String, Object>> serviceTraces(String serviceRaw, String windowRaw, String limitRaw) {
        Map<String, Object> data = envelope();
        String service = serviceRaw == null ? "" : serviceRaw.trim();
        if (service.isEmpty() || service.length() > 64) {
            data.put("service", serviceRaw);
            return CommonResult.failed(400L, "SERVICE_TRACES_SERVICE_INVALID", data);
        }
        String window = blank(windowRaw) ? "15m" : windowRaw.trim();
        WindowSpec spec = OBSERVABILITY_WINDOWS.get(window);
        if (spec == null) {
            data.put("service", service);
            data.put("window", windowRaw);
            return CommonResult.failed(400L, "SERVICE_TRACES_WINDOW_INVALID", data);
        }
        int limit = DEFAULT_SERVICE_TRACES_LIMIT;
        if (!blank(limitRaw)) {
            Integer parsed = parsePositiveInt(limitRaw.trim());
            if (parsed == null || parsed < 1 || parsed > MAX_SERVICE_TRACES_LIMIT) {
                data.put("service", service);
                data.put("window", window);
                data.put("limit", limitRaw);
                return CommonResult.failed(400L, "SERVICE_TRACES_LIMIT_INVALID", data);
            }
            limit = parsed;
        }
        data.put("service", service);
        data.put("window", window);
        data.put("env", observabilityEnv);
        data.put("limit", limit);
        data.put("source", "zipkin");
        data.put("traces", new ArrayList<>());
        data.put("coverage", defaultServiceMapCoverage());

        if (!(traceStore instanceof TraceWindowStore windowStore)) {
            markPartial(data, "zipkin", "ZIPKIN_NOT_CONFIGURED", false);
            return CommonResult.success(data);
        }
        long endTsMillis = clock.millis();
        WindowScan scan = scanServiceWindow(windowStore, service, endTsMillis, spec.windowMillis());
        if (scan.failed()) {
            markPartial(data, "zipkin", scan.failureCode(),
                    scan.failureStatus() == TraceStore.Status.UNAVAILABLE);
            return CommonResult.success(data);
        }
        ServiceTraceSummarizer.Result summaries =
                ServiceTraceSummarizer.summarize(scan.traces(), service, limit);
        List<String> warnings = new ArrayList<>();
        if (scan.truncated()) {
            warnings.add(ServiceMapAggregator.WARNING_TRACE_LIMIT_REACHED);
        }
        data.put("traces", traceSummaryMaps(summaries.traces()));
        data.put("coverage", coverageMap(new ServiceMapAggregator.Coverage(
                serviceMapTraceLimit, summaries.traces_scanned(), scan.truncated(),
                summaries.services_seen(), ServiceMapAggregator.METRIC_BASIS, warnings)));
        if (scan.truncated()) {
            data.put("partial", true);
        }
        return CommonResult.success(data);
    }

    /** Z-P4 按服务窗口拉取：复用 T-P1/T-P2 的 TraceWindowStore、trace 预算与截断口径。 */
    private WindowScan scanServiceWindow(TraceWindowStore windowStore, String service,
                                         long endTsMillis, long windowMillis) {
        TraceWindowStore.TraceWindowFetch fetch =
                windowStore.tracesByService(service, endTsMillis, windowMillis, serviceMapTraceLimit);
        if (fetch == null) {
            return WindowScan.failure(TraceStore.Status.UNAVAILABLE, "ZIPKIN_UNAVAILABLE");
        }
        if (!fetch.ok()) {
            return WindowScan.failure(fetch.status(), fetch.errorCode());
        }
        List<TraceWindowStore.WindowTrace> merged = ServiceMapAggregator.mergeTraces(fetch.traces());
        boolean truncated = fetch.truncated() || merged.size() >= serviceMapTraceLimit;
        return new WindowScan(false, null, null, List.of(service), merged, truncated);
    }

    /** T-P1/T-P2 共用的窗口拉取：服务列表 → 按服务拉 trace（共享 trace 预算、按 traceId 合并）。 */
    private WindowScan scanWindow(TraceWindowStore windowStore, long endTsMillis, long windowMillis) {
        TraceWindowStore.ServiceList serviceList = windowStore.services();
        if (serviceList == null) {
            return WindowScan.failure(TraceStore.Status.UNAVAILABLE, "ZIPKIN_UNAVAILABLE");
        }
        if (!serviceList.ok()) {
            return WindowScan.failure(serviceList.status(), serviceList.errorCode());
        }
        List<String> services = new ArrayList<>(new LinkedHashSet<>(serviceList.services()));
        services.removeIf(OpsObservabilityService::blank);
        Collections.sort(services);
        Map<String, List<TraceStore.SpanView>> mergedTraces = new LinkedHashMap<>();
        boolean truncated = false;
        int anonymous = 0;
        for (String service : services) {
            int remaining = serviceMapTraceLimit - mergedTraces.size();
            if (remaining <= 0) {
                truncated = true;
                break;
            }
            TraceWindowStore.TraceWindowFetch fetch =
                    windowStore.tracesByService(service, endTsMillis, windowMillis, remaining);
            if (fetch == null) {
                return WindowScan.failure(TraceStore.Status.UNAVAILABLE, "ZIPKIN_UNAVAILABLE");
            }
            if (!fetch.ok()) {
                return WindowScan.failure(fetch.status(), fetch.errorCode());
            }
            if (fetch.truncated()) {
                truncated = true;
            }
            for (TraceWindowStore.WindowTrace trace : fetch.traces()) {
                if (trace == null) {
                    continue;
                }
                String key = trace.traceId() == null || trace.traceId().isBlank()
                        ? "__anon_" + (anonymous++) : trace.traceId();
                List<TraceStore.SpanView> bucket = mergedTraces.get(key);
                if (bucket == null) {
                    if (mergedTraces.size() >= serviceMapTraceLimit) {
                        truncated = true;
                        break;
                    }
                    bucket = new ArrayList<>();
                    mergedTraces.put(key, bucket);
                }
                bucket.addAll(trace.spans());
            }
            if (mergedTraces.size() >= serviceMapTraceLimit) {
                truncated = true;
                break;
            }
        }
        List<TraceWindowStore.WindowTrace> traces = new ArrayList<>();
        for (Map.Entry<String, List<TraceStore.SpanView>> entry : mergedTraces.entrySet()) {
            traces.add(new TraceWindowStore.WindowTrace(entry.getKey(), entry.getValue()));
        }
        return new WindowScan(false, null, null, services, traces, truncated);
    }

    private static boolean containsServiceSpan(List<TraceWindowStore.WindowTrace> traces, String service) {
        for (TraceWindowStore.WindowTrace trace : traces) {
            if (trace == null) {
                continue;
            }
            for (TraceStore.SpanView span : trace.spans()) {
                if (span != null && service.equals(ServiceMapAggregator.serviceOf(span))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Integer parsePositiveInt(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Map<String, Object> defaultServiceMapCoverage() {
        return coverageMap(new ServiceMapAggregator.Coverage(
                serviceMapTraceLimit, 0, false, List.of(), ServiceMapAggregator.METRIC_BASIS, List.of()));
    }

    private static Map<String, Object> coverageMap(ServiceMapAggregator.Coverage coverage) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("trace_limit", coverage.trace_limit());
        map.put("traces_scanned", coverage.traces_scanned());
        map.put("truncated", coverage.truncated());
        map.put("services_seen", coverage.services_seen());
        map.put("metric_basis", coverage.metric_basis());
        map.put("warnings", coverage.warnings());
        return map;
    }

    private static Map<String, Object> metricsCoverageMap(int traceLimit, int tracesScanned, boolean truncated,
                                                          List<String> warnings) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("trace_limit", traceLimit);
        map.put("traces_scanned", tracesScanned);
        map.put("truncated", truncated);
        map.put("metric_basis", ServiceMapAggregator.METRIC_BASIS);
        map.put("warnings", warnings);
        return map;
    }

    private static List<Map<String, Object>> emptyBucketMaps(Instant windowStart, int stepSeconds, int bucketCount) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < bucketCount; i++) {
            Map<String, Object> bucket = new LinkedHashMap<>();
            bucket.put("bucket_start", windowStart.plusSeconds((long) i * stepSeconds).toString());
            bucket.put("requests", 0L);
            bucket.put("error_count", 0L);
            bucket.put("error_rate", null);
            bucket.put("p50_ms", null);
            bucket.put("p90_ms", null);
            bucket.put("p99_ms", null);
            out.add(bucket);
        }
        return out;
    }

    private static List<Map<String, Object>> bucketMaps(List<ServiceMetricsAggregator.BucketMetric> buckets) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ServiceMetricsAggregator.BucketMetric bucket : buckets) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("bucket_start", bucket.bucket_start());
            map.put("requests", bucket.requests());
            map.put("error_count", bucket.error_count());
            map.put("error_rate", bucket.error_rate());
            map.put("p50_ms", bucket.p50_ms());
            map.put("p90_ms", bucket.p90_ms());
            map.put("p99_ms", bucket.p99_ms());
            out.add(map);
        }
        return out;
    }

    private static List<Map<String, Object>> dependencyMaps(
            List<ServiceMetricsAggregator.DependencyMetric> dependencies) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ServiceMetricsAggregator.DependencyMetric dependency : dependencies) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("service", dependency.service());
            map.put("calls", dependency.calls());
            map.put("error_count", dependency.error_count());
            map.put("error_rate", dependency.error_rate());
            map.put("p50_ms", dependency.p50_ms());
            map.put("p95_ms", dependency.p95_ms());
            out.add(map);
        }
        return out;
    }

    private static List<Map<String, Object>> nodeMaps(List<ServiceMapAggregator.NodeMetric> nodes) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ServiceMapAggregator.NodeMetric node : nodes) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("service", node.service());
            map.put("span_count", node.span_count());
            map.put("error_count", node.error_count());
            map.put("error_rate", node.error_rate());
            map.put("p50_ms", node.p50_ms());
            map.put("p90_ms", node.p90_ms());
            map.put("p99_ms", node.p99_ms());
            out.add(map);
        }
        return out;
    }

    private static List<Map<String, Object>> traceSummaryMaps(
            List<ServiceTraceSummarizer.TraceSummary> summaries) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ServiceTraceSummarizer.TraceSummary summary : summaries) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("trace_id", summary.trace_id());
            map.put("entry_operation", summary.entry_operation());
            map.put("start_at", summary.start_at());
            map.put("duration_us", summary.duration_us());
            map.put("error", summary.error());
            map.put("span_count", summary.span_count());
            out.add(map);
        }
        return out;
    }

    private static List<Map<String, Object>> edgeMaps(List<ServiceMapAggregator.EdgeMetric> edges) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ServiceMapAggregator.EdgeMetric edge : edges) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("source", edge.source());
            map.put("target", edge.target());
            map.put("calls", edge.calls());
            map.put("error_count", edge.error_count());
            map.put("error_rate", edge.error_rate());
            map.put("p50_ms", edge.p50_ms());
            map.put("p95_ms", edge.p95_ms());
            out.add(map);
        }
        return out;
    }

    private record WindowSpec(long windowMillis, int stepSeconds, int bucketCount) {
    }

    private record WindowScan(boolean failed, TraceStore.Status failureStatus, String failureCode,
                              List<String> services, List<TraceWindowStore.WindowTrace> traces,
                              boolean truncated) {

        static WindowScan failure(TraceStore.Status status, String errorCode) {
            return new WindowScan(true, status, errorCode, List.of(), List.of(), false);
        }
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
}
