package com.dev.mall.admin.ops.observability;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 运维总览的业务层（F-P3-2 从 {@code OpsDashboardController} 原样搬出）。
 *
 * <p>一次返回六段数据 —— kpis / trend / type_distribution / service_health / repair_outcomes / recent，
 * 外加 L4b 的 diagnosis_runtime / pipeline_health / evaluation_summary、http_error_rate 与 E-P3 的 incident_metrics。只读，没有任何写库语句。
 *
 * <p>窗口锚点取数据库的 NOW()，不使用宿主时钟：数据库时区与 JVM 时区相差数小时时（容器通常跑在 UTC），
 * 用 LocalDateTime.now() 当锚点会让"窗口内"的判断静默错位。桶骨架由该锚点算出，行归属也在 SQL 侧截断，
 * 两者边界一致，命中窗口的每一行必然落进已铺出的某个桶。
 *
 * <p>读不到就报读不到：service_health 拿不到读数时 status=UNKNOWN、latency_ms 与 availability 为 null
 * （可用性没有数据来源，恒为 null）；成功率分母为 0 时为 null；聚合查询失败时整个接口返回
 * DASHBOARD_AGGREGATION_FAILED，不返回全 0 的空结果。
 *
 * <p>SQL 全部在 {@link OpsDashboardRepository}；接口类只做转交。返回码、日志文案与拆分前逐字一致。
 */
@Service
public class OpsDashboardService {

    private static final Logger LOGGER = LoggerFactory.getLogger("com.dev.mall.admin.ops.observability.OpsDashboardController");

    private static final ObjectMapper JSON = new ObjectMapper();

    /** range 参数对应的窗口小时数，只支持 24h 与 7d 两档。 */
    private static final Map<String, Integer> RANGE_HOURS = Map.of("24h", 24, "7d", 24 * 7);
    /** distWindow 参数 ⇒（窗口跨度分钟, 桶宽分钟）。四档都切 12 个桶：60/5、180/15、360/30、720/60。 */
    private static final Map<String, OpsDashboardRepository.DistWindow> DIST_WINDOWS = Map.of(
            "1h", new OpsDashboardRepository.DistWindow(60, 5),
            "3h", new OpsDashboardRepository.DistWindow(180, 15),
            "6h", new OpsDashboardRepository.DistWindow(360, 30),
            "12h", new OpsDashboardRepository.DistWindow(720, 60));

    private static final int HEALTH_TIMEOUT_MS = 2000;
    private static final long HEALTH_CACHE_MS = 30_000L;

    private static final IErrorCode RANGE_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "DASHBOARD_RANGE_INVALID: range 只能是 24h 或 7d";
        }
    };

    private static final IErrorCode DIST_WINDOW_INVALID = new IErrorCode() {
        @Override
        public long getCode() {
            return 400;
        }

        @Override
        public String getMessage() {
            return "DASHBOARD_DIST_WINDOW_INVALID: distWindow 只能是 1h、3h、6h 或 12h";
        }
    };

    private final OpsDashboardRepository repository;
    /** 服务发现客户端，可以缺失（测试环境会关掉 Nacos）；缺失时目标服务只能报 UNKNOWN。 */
    private final DiscoveryClient discoveryClient;
    /** 服务发现之外的补充探活目标，逗号分隔的服务名，默认为空；端口来自服务实例信息，不在代码里写死。 */
    private final String extraHealthTargets;
    /** 24 小时 HTTP 5xx 错误率「阈值内」判定线；缺省 0.05 与指标规则 M1 的 threshold 同值。 */
    private final double errorRateThreshold;

    private final HttpClient healthClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(HEALTH_TIMEOUT_MS))
            .build();

    /** 最近一次服务健康结果及其构建时间，用于 30 秒缓存。 */
    private volatile List<Map<String, Object>> healthCache;
    private volatile long healthCacheAt;

    public OpsDashboardService(OpsDashboardRepository repository,
                               ObjectProvider<DiscoveryClient> discoveryClientProvider,
                               @Value("${mall.ops.dashboard.services:}") String extraHealthTargets,
                               @Value("${mall.ops.dashboard.error-rate-threshold:0.05}") double errorRateThreshold) {
        this.repository = repository;
        this.discoveryClient = discoveryClientProvider == null ? null : discoveryClientProvider.getIfAvailable();
        this.extraHealthTargets = extraHealthTargets == null ? "" : extraHealthTargets;
        this.errorRateThreshold = errorRateThreshold;
    }

    /** 六段总览。参数非法时返回带固定错误码的结构化错误。 */
    public CommonResult<Map<String, Object>> dashboard(String range, String distWindow) {
        Integer rangeHours = RANGE_HOURS.get(range);
        if (rangeHours == null) {
            return CommonResult.failed(RANGE_INVALID);
        }
        OpsDashboardRepository.DistWindow dist = DIST_WINDOWS.get(distWindow);
        if (dist == null) {
            return CommonResult.failed(DIST_WINDOW_INVALID);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        try (Connection conn = repository.open()) {
            LocalDateTime now = repository.dbNow(conn);
            LocalDateTime windowStart = now.minusHours(rangeHours);
            long[] repair = repository.repairAggregates(conn, windowStart, now);
            long denominator = repair[0] + repair[1];
            Double successRate = denominator == 0 ? null : (double) repair[0] / denominator;

            data.put("kpis", repository.kpis(conn, now, windowStart, successRate));
            data.put("trend", repository.trend(conn, now, rangeHours));
            data.put("type_distribution", repository.typeDistribution(conn, now, dist));
            data.put("severity_distribution", repository.severityDistribution(conn, now, dist));
            data.put("service_health", serviceHealth());
            data.put("repair_outcomes", repairOutcomes(repair));
            data.put("recent", repository.recent(conn));
            // L4b：运行指标 / 数据源健康 / 评测摘要（旧六段字段语义不变）
            data.put("diagnosis_runtime", repository.diagnosisRuntime(conn, windowStart, now));
            data.put("pipeline_health", repository.pipelineHealth(conn, now));
            data.put("evaluation_summary", evaluationSummary());
            // 异常事件中心第 4 张指标卡：24 小时 HTTP 5xx 错误率（固定 24h 窗，不随 range 变）
            LocalDateTime rateWindowStart = now.minusHours(OpsHttpErrorRate.WINDOW_HOURS);
            data.put("http_error_rate", OpsHttpErrorRate.evaluate(
                    repository.httpErrorRateSnapshots(conn, rateWindowStart, now),
                    rateWindowStart, now, errorRateThreshold));
            // 异常事件中心扩展指标（E-P3）：严重度拆分 / 较昨日 / 处理耗时变化与 7 日趋势 / 本周事件
            data.put("incident_metrics", repository.incidentMetrics(conn, now, rangeHours));
        } catch (Exception e) {
            LOGGER.error("DASHBOARD_AGGREGATION_FAILED（详见服务端日志）", e);
            return CommonResult.failed("DASHBOARD_AGGREGATION_FAILED");
        }
        return CommonResult.success(data);
    }

    /** L4b 运行指标段。供 {@code OpsDashboardRuntimeIT} 用同一连接直接取段（拆分前是控制器私有方法）。 */
    public Map<String, Object> diagnosisRuntime(Connection conn, LocalDateTime from, LocalDateTime to)
            throws Exception {
        return repository.diagnosisRuntime(conn, from, to);
    }

    /** L4b/L4c 数据源与作业健康段。供 {@code OpsDashboardRuntimeIT} 用同一连接直接取段。 */
    public Map<String, Object> pipelineHealth(Connection conn, LocalDateTime now) throws Exception {
        return repository.pipelineHealth(conn, now);
    }

    /**
     * 段 4：服务健康。聚合各服务的 {@code /actuator/health}。
     * 目标清单 = 服务发现中的服务名 + {@code mall.ops.dashboard.services} 里的补充项；
     * 单次探活超时 2 秒，整段结果缓存 30 秒。
     */
    private List<Map<String, Object>> serviceHealth() {
        List<Map<String, Object>> cached = healthCache;
        if (cached != null && System.currentTimeMillis() - healthCacheAt < HEALTH_CACHE_MS) {
            return cached;
        }
        synchronized (this) {
            cached = healthCache;
            if (cached != null && System.currentTimeMillis() - healthCacheAt < HEALTH_CACHE_MS) {
                return cached;
            }
            List<Map<String, Object>> fresh = buildServiceHealth();
            healthCache = fresh;
            healthCacheAt = System.currentTimeMillis();
            return fresh;
        }
    }

    private List<Map<String, Object>> buildServiceHealth() {
        TreeSet<String> targets = new TreeSet<>();
        if (discoveryClient != null) {
            try {
                targets.addAll(discoveryClient.getServices());
            } catch (Exception ignore) {
                // 服务发现本身不可用：下面每个目标都会读成 UNKNOWN，不在这里编一份"全健康"清单
            }
        }
        for (String extra : extraHealthTargets.split(",")) {
            if (!extra.isBlank()) {
                targets.add(extra.trim());
            }
        }
        List<Map<String, Object>> health = new ArrayList<>();
        for (String service : targets) {
            health.add(probe(service));
        }
        return health;
    }

    /** 探测单个服务的健康状态；任何拿不到读数的情况都返回 UNKNOWN。 */
    private Map<String, Object> probe(String service) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("service", service);
        row.put("status", "UNKNOWN");
        row.put("latency_ms", null);
        row.put("availability", null); // 没有可用性数据来源，恒为 null，不编一个看似合理的数值

        ServiceInstance instance = firstInstance(service);
        if (instance == null) {
            return row;
        }
        long beganAt = System.nanoTime();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(instance.getUri() + "/actuator/health"))
                    .timeout(Duration.ofMillis(HEALTH_TIMEOUT_MS))
                    .GET()
                    .build();
            HttpResponse<String> response = healthClient.send(request, HttpResponse.BodyHandlers.ofString());
            long elapsedMs = (System.nanoTime() - beganAt) / 1_000_000L;
            if (response.statusCode() != 200) {
                return row; // 拿不到可解析的读数就维持 UNKNOWN，不按状态码反推 DOWN
            }
            String status = JSON.readTree(response.body()).path("status").asText("");
            String mapped = switch (status) {
                case "UP" -> "HEALTHY";
                case "DOWN" -> "DOWN";
                case "DEGRADED", "OUT_OF_SERVICE" -> "DEGRADED";
                default -> "UNKNOWN";
            };
            row.put("status", mapped);
            if (!"UNKNOWN".equals(mapped)) {
                row.put("latency_ms", elapsedMs); // 填这一次真实量到的往返耗时，没量到就不填
            }
            return row;
        } catch (Exception e) {
            return row; // 超时或连不上 ⇒ 维持 UNKNOWN
        }
    }

    /** 取服务的第一个可用实例；没有服务发现或取不到时返回 null。 */
    private ServiceInstance firstInstance(String service) {
        if (discoveryClient == null) {
            return null;
        }
        try {
            List<ServiceInstance> instances = discoveryClient.getInstances(service);
            return instances == null || instances.isEmpty() ? null : instances.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    /** 段 5：修复结果计数，按结果码分列。 */
    private Map<String, Object> repairOutcomes(long[] repair) {
        Map<String, Object> outcomes = new LinkedHashMap<>();
        outcomes.put("verified", repair[0]);
        outcomes.put("failed", repair[1]);
        outcomes.put("already_paid_other", repair[2]);
        outcomes.put("not_effective", repair[3]);
        outcomes.put("inconclusive", repair[4]);
        outcomes.put("total_terminal", repair[5]);
        return outcomes;
    }

    /** 评测摘要：本轮没有已发布的真实模型报告 ⇒ null（⛔ 请求看板时临时调模型）。 */
    private Object evaluationSummary() {
        return null;
    }
}
