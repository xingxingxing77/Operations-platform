package com.dev.mall.admin.shared.observability;

import com.alibaba.druid.pool.DruidDataSource;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * C-P2 指标快照采集器：把"服务自己知道的运行时读数"整理成一个只读 JSON。
 *
 * <p>为什么不在 mall-ai 直接连 JVM：管理端口/内部指标属于进程自身事实，由 Java 侧读最准；
 * Python 只负责按周期调用并落 `ops_observation_snapshot`（零新表）。
 *
 * <p>口径先说清楚（C-P3 的阈值规则按这个口径写）：
 * <ul>
 *   <li><b>HTTP 计数时间窗 = 进程启动至今</b>。`http.total` 与 `http.histogram_window_total`
 *       都取同一个 Timer 快照，C-P3 对两次快照做差即可得到两次采集之间的固定窗口。</li>
 *   <li><b>SLO 桶保留窗 = 3650 天</b>（application.yml 的 `expiry`）。固定边界直方图只保存常量级计数，
 *       不再按 Micrometer 默认的 40 秒小窗轮换；若服务真的跨过保留窗或重启，差分必须按负增量拒绝。</li>
 *   <li><b>5xx 率</b> = `http.server.requests` 里 status 以 5 开头（或 outcome=SERVER_ERROR）的计数 / 总计数。</li>
 *   <li><b>p95 / p99</b> = 把各 tag 组合的 SLO 桶按边界合并后求分位（需要
 *       `management.metrics.distribution.slo.http.server.requests=1ms,5ms,…`；没开就报 null + missing）。</li>
 *   <li><b>连接池</b>：本项目用 Druid，采集器同时兼容 Hikari；都不是就报 missing，⛔ 不猜。</li>
 *   <li><b>MQ 深度</b>：admin 没有 amqp 依赖，本项固定 missing；队列深度由 `jobs/ops_observe.py` 的
 *       rabbitmq 观察器采集（同一个 `ops_observation_snapshot` 表，`source=rabbitmq`）。</li>
 *   <li><b>线程池</b>：只报容器里的 `Executor` bean；两个服务内部的私有线程池不在容器里，v0 报 missing。</li>
 *   <li><b>Redis 内存</b>：R-P8 起从 Redis 读 `used_memory` 与 `maxmemory`（都是字节）；
 *       `utilization = used_memory / maxmemory`（上限未设即 `maxmemory=0` 时为 null）。
 *       连不上或字段缺失报 missing，⛔ 不冒充 0。</li>
 * </ul>
 */
@Component
public class MetricsSnapshotCollector {

    private static final Logger LOGGER = LoggerFactory.getLogger(MetricsSnapshotCollector.class);
    private static final String HTTP_TIMER = "http.server.requests";
    private static final Duration HTTP_HISTOGRAM_RETENTION = Duration.ofDays(3650);

    private final MeterRegistry meterRegistry;
    private final ObjectProvider<DataSource> dataSourceProvider;
    private final ApplicationContext applicationContext;
    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;

    public MetricsSnapshotCollector(MeterRegistry meterRegistry,
                                    ObjectProvider<DataSource> dataSourceProvider,
                                    ApplicationContext applicationContext,
                                    ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this.meterRegistry = meterRegistry;
        this.dataSourceProvider = dataSourceProvider;
        this.applicationContext = applicationContext;
        this.redisTemplateProvider = redisTemplateProvider;
    }

    /** HTTP 计时器创建前固定 SLO 直方图的保留窗，避免默认约 40 秒轮换。 */
    static MeterFilter httpHistogramWindowFilter() {
        return new MeterFilter() {
            @Override
            public DistributionStatisticConfig configure(Meter.Id id,
                                                         DistributionStatisticConfig config) {
                if (!HTTP_TIMER.equals(id.getName())) {
                    return config;
                }
                return DistributionStatisticConfig.builder()
                        .expiry(HTTP_HISTOGRAM_RETENTION)
                        .bufferLength(1)
                        .build()
                        .merge(config);
            }
        };
    }

    /** 一次快照；`missing` 里逐项列出没拿到的字段，`completeness` 只看核心两项（HTTP + 连接池）。 */
    public Map<String, Object> snapshot() {
        List<String> missing = new ArrayList<>();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("observed_at", Instant.now().toString());
        data.put("window", "process_lifetime");
        data.put("process_started_at",
                Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()).toString());

        Map<String, Object> http = httpSnapshot(missing);
        data.put("http", http);
        Map<String, Object> datasource = dataSourceSnapshot(missing);
        data.put("datasource", datasource);
        data.put("gc", gcSnapshot());
        data.put("executors", executorSnapshot(missing));
        data.put("redis", redisSnapshot(missing));
        data.put("mq", Map.of(
                "completeness", "missing",
                "reason", "admin 未接 amqp；队列深度由 jobs/ops_observe.py 的 rabbitmq 观察器采集"));
        missing.add("mq");

        data.put("missing", missing);
        boolean coreComplete = longValue(http.get("total")) > 0
                && "complete".equals(datasource.get("completeness"));
        data.put("completeness", coreComplete ? "complete" : "partial");
        return data;
    }

    private Map<String, Object> httpSnapshot(List<String> missing) {
        Collection<Timer> timers = meterRegistry.find(HTTP_TIMER).timers();
        long total = 0L;
        long histogramWindowTotal = 0L;
        long serverErrors = 0L;
        SortedMap<Double, Double> buckets = new TreeMap<>();

        for (Timer timer : timers) {
            HistogramSnapshot snapshot = timer.takeSnapshot();
            long count = snapshot.count();
            total += count;
            histogramWindowTotal += count;
            String status = timer.getId().getTag("status");
            String outcome = timer.getId().getTag("outcome");
            if ((status != null && status.startsWith("5"))
                    || "SERVER_ERROR".equalsIgnoreCase(outcome)) {
                serverErrors += count;
            }
            CountAtBucket[] counts = snapshot.histogramCounts();
            if (counts != null && counts.length > 0) {
                for (CountAtBucket bucket : counts) {
                    if (!Double.isInfinite(bucket.bucket())) {
                        buckets.merge(bucket.bucket(), bucket.count(), Double::sum);
                    }
                }
            }
        }

        // 分位的分母必须用"真的进了桶的样本数"，不能用 global total：
        // 真栈现证（2026-12-07）有个别 timer 没有 SLO 桶（或样本早于桶配置），用 total 会让
        // 目标分位永远达不到，最后落到 lastKey（10s）—— 表现为 p95 突然变成 10000ms。
        double covered = buckets.isEmpty() ? 0d : buckets.values().stream()
                .mapToDouble(Double::doubleValue).max().orElse(0d);
        Map<String, Object> http = new LinkedHashMap<>();
        http.put("total", total);
        http.put("total_scope", "since_process_start");
        http.put("server_errors", serverErrors);
        http.put("server_error_rate", total == 0 ? null : round(serverErrors / (double) total, 4));
        http.put("histogram_window", "rolling_3650d");
        http.put("histogram_window_total", histogramWindowTotal);
        http.put("histogram_samples", (long) covered);
        List<Map<String, Object>> bucketList = new ArrayList<>();
        for (Map.Entry<Double, Double> bucket : buckets.entrySet()) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("le_ms", round(bucket.getKey() / 1_000_000.0, 3));
            one.put("cumulative_count", Math.round(bucket.getValue()));
            bucketList.add(one);
        }
        Map<String, Object> infinity = new LinkedHashMap<>();
        infinity.put("le_ms", null);
        infinity.put("le", "+Inf");
        infinity.put("cumulative_count", histogramWindowTotal);
        bucketList.add(infinity);
        http.put("histogram_buckets", bucketList);
        http.put("p95_ms", histogramWindowTotal > 0 && covered > 0
                ? percentileMs(buckets, covered, 0.95) : null);
        http.put("p99_ms", histogramWindowTotal > 0 && covered > 0
                ? percentileMs(buckets, covered, 0.99) : null);
        if (histogramWindowTotal == 0) {
            missing.add("http.p95_ms");
            missing.add("http.p99_ms");
        } else if (covered < histogramWindowTotal) {
            // 分位只覆盖了部分样本：数值可用，但必须让读的人知道分母不是全量。
            missing.add("http.percentile_partial");
        }
        return http;
    }

    private Map<String, Object> dataSourceSnapshot(List<String> missing) {
        DataSource dataSource = dataSourceProvider.getIfAvailable();
        if (dataSource == null) {
            missing.add("datasource");
            return Map.of("completeness", "missing", "reason", "容器里没有 DataSource");
        }
        try {
            DruidDataSource druid = dataSource.unwrap(DruidDataSource.class);
            return druidSnapshot(druid);
        } catch (Exception ignored) {
            // 不是 Druid，继续试 Hikari
        }
        try {
            HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
            return hikariSnapshot(hikari);
        } catch (Exception ignored) {
            // 两种都不是
        }
        missing.add("datasource");
        return Map.of("completeness", "missing", "reason", "连接池类型未识别（支持 Druid/Hikari）");
    }

    private Map<String, Object> druidSnapshot(DruidDataSource druid) {
        Map<String, Object> pool = new LinkedHashMap<>();
        pool.put("kind", "druid");
        pool.put("active", druid.getActiveCount());
        pool.put("pooling", druid.getPoolingCount());
        pool.put("max", druid.getMaxActive());
        pool.put("waiting", druid.getWaitThreadCount());
        pool.put("completeness", "complete");
        return pool;
    }

    private Map<String, Object> hikariSnapshot(HikariDataSource hikari) {
        HikariPoolMXBean pool = hikari.getHikariPoolMXBean();
        if (pool == null) {
            return Map.of("kind", "hikari", "completeness", "missing",
                    "reason", "HikariPoolMXBean 未初始化（数据源还没启动）");
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("kind", "hikari");
        snapshot.put("active", pool.getActiveConnections());
        snapshot.put("pooling", pool.getIdleConnections());
        snapshot.put("max", hikari.getMaximumPoolSize());
        snapshot.put("waiting", pool.getThreadsAwaitingConnection());
        snapshot.put("completeness", "complete");
        return snapshot;
    }

    private Map<String, Object> redisSnapshot(List<String> missing) {
        StringRedisTemplate template = redisTemplateProvider.getIfAvailable();
        if (template == null) {
            missing.add("redis");
            return Map.of("completeness", "missing", "reason", "容器里没有 StringRedisTemplate");
        }
        Map<String, Object> read;
        try {
            read = template.execute((RedisCallback<Map<String, Object>>) connection -> {
                Properties memory = connection.info("memory");
                Properties config = connection.getConfig("maxmemory");
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("used_memory", parseRedisLong(memory, "used_memory"));
                one.put("maxmemory", parseRedisLong(config, "maxmemory"));
                return one;
            });
        } catch (Exception exc) {
            LOGGER.warn("Redis 内存读数采集失败：{}", exc.toString());
            missing.add("redis");
            return Map.of("completeness", "missing", "reason", "Redis 不可用或读取失败");
        }
        if (read == null || !(read.get("used_memory") instanceof Number)
                || !(read.get("maxmemory") instanceof Number)) {
            missing.add("redis");
            return Map.of("completeness", "missing", "reason", "Redis 内存字段缺失");
        }
        long usedMemory = ((Number) read.get("used_memory")).longValue();
        long maxMemory = ((Number) read.get("maxmemory")).longValue();
        Map<String, Object> redis = new LinkedHashMap<>();
        redis.put("completeness", "complete");
        redis.put("used_memory", usedMemory);
        redis.put("maxmemory", maxMemory);
        if (maxMemory > 0) {
            redis.put("utilization", round(usedMemory / (double) maxMemory, 4));
        } else {
            redis.put("utilization", null);
            missing.add("redis.utilization");
        }
        return redis;
    }

    private static long parseRedisLong(Properties properties, String key) {
        String raw = properties == null ? null : properties.getProperty(key);
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("Redis 字段缺失：" + key);
        }
        long value = Long.parseLong(raw.trim());
        if (value < 0) {
            throw new IllegalStateException("Redis 字段为负数：" + key + "=" + value);
        }
        return value;
    }

    private Map<String, Object> gcSnapshot() {
        long collections = 0L;
        long collectionTimeMs = 0L;
        List<Map<String, Object>> collectors = new ArrayList<>();
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long count = Math.max(0L, gc.getCollectionCount());
            long time = Math.max(0L, gc.getCollectionTime());
            collections += count;
            collectionTimeMs += time;
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("name", gc.getName());
            one.put("collections", count);
            one.put("collection_time_ms", time);
            collectors.add(one);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("collections", collections);
        data.put("collection_time_ms", collectionTimeMs);
        data.put("collectors", collectors);
        return data;
    }

    private List<Map<String, Object>> executorSnapshot(List<String> missing) {
        List<Map<String, Object>> executors = new ArrayList<>();
        for (Map.Entry<String, Executor> entry : applicationContext.getBeansOfType(Executor.class).entrySet()) {
            ThreadPoolExecutor pool = threadPoolOf(entry.getValue());
            if (pool == null) {
                continue;
            }
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("name", entry.getKey());
            one.put("active", pool.getActiveCount());
            one.put("pool_size", pool.getPoolSize());
            one.put("queue_size", pool.getQueue().size());
            one.put("queue_capacity", pool.getQueue().size() + pool.getQueue().remainingCapacity());
            executors.add(one);
        }
        if (executors.isEmpty()) {
            missing.add("executors");
        }
        return executors;
    }

    private static ThreadPoolExecutor threadPoolOf(Executor executor) {
        if (executor instanceof ThreadPoolTaskExecutor taskExecutor) {
            return taskExecutor.getThreadPoolExecutor();
        }
        if (executor instanceof ThreadPoolExecutor threadPool) {
            return threadPool;
        }
        return null;
    }

    /** 桶边界单位是纳秒（Timer 内部记录单位，实测 SLO 1ms 的桶 = 1_000_000），换算成毫秒返回。 */
    private static Double percentileMs(SortedMap<Double, Double> buckets, double covered, double percentile) {
        if (covered <= 0 || buckets.isEmpty()) {
            return null;
        }
        double target = covered * percentile;
        for (Map.Entry<Double, Double> bucket : buckets.entrySet()) {
            if (bucket.getValue() >= target) {
                return round(bucket.getKey() / 1_000_000.0, 1);
            }
        }
        return round(buckets.lastKey() / 1_000_000.0, 1);
    }

    private static double round(double value, int decimals) {
        double factor = Math.pow(10, decimals);
        return Math.round(value * factor) / factor;
    }

    private static long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return 0L;
    }
}
