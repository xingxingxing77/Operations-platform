package com.dev.mall.admin.shared.observability;

import com.dev.mall.admin.shared.observability.MetricsSnapshotCollector;

import com.alibaba.druid.pool.DruidDataSource;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * C-P2 指标快照的口径判据：5xx 率、p95/p99、连接池、GC、线程池、缺项。
 *
 * <p>不起 Spring：MeterRegistry 用 SimpleMeterRegistry 真记计时器，DataSource/上下文用桩。
 * 时间窗是"启动至今"（累计值），所以断言的是累计计数，不用等待窗口。
 */
@DisplayName("C-P2 指标快照采集器")
class MetricsSnapshotCollectorTest {

    private final SimpleMeterRegistry registry = registryWithHttpWindow();
    private ThreadPoolExecutor pool;

    private static SimpleMeterRegistry registryWithHttpWindow() {
        SimpleMeterRegistry target = new SimpleMeterRegistry();
        target.config().meterFilter(MetricsSnapshotCollector.httpHistogramWindowFilter());
        return target;
    }

    @AfterEach
    void tearDown() {
        registry.close();
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<DataSource> dataSourceProvider(DataSource dataSource) {
        ObjectProvider<DataSource> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(dataSource);
        return provider;
    }

    private ApplicationContext contextWithExecutors(Map<String, Executor> executors) {
        ApplicationContext context = mock(ApplicationContext.class);
        when(context.getBeansOfType(Executor.class)).thenReturn(executors);
        return context;
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<StringRedisTemplate> redisProvider(StringRedisTemplate template) {
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(template);
        return provider;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private StringRedisTemplate redisReturning(long usedMemory, long maxMemory) {
        RedisConnection connection = mock(RedisConnection.class);
        Properties memory = new Properties();
        memory.setProperty("used_memory", Long.toString(usedMemory));
        Properties config = new Properties();
        config.setProperty("maxmemory", Long.toString(maxMemory));
        when(connection.info("memory")).thenReturn(memory);
        when(connection.getConfig("maxmemory")).thenReturn(config);
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        doAnswer(invocation -> ((RedisCallback<?>) invocation.getArgument(0)).doInRedis(connection))
                .when(template).execute(any(RedisCallback.class));
        return template;
    }

    private void record(String status, String outcome, long count, long millis) {
        record(registry, status, outcome, count, millis);
    }

    private void record(SimpleMeterRegistry target, String status, String outcome, long count, long millis) {
        Timer timer = Timer.builder("http.server.requests")
                .tag("status", status)
                .tag("outcome", outcome)
                // 与 application.yml 的 SLO 桶同一组边界：publishPercentileHistogram 在本版本
                // SimpleMeterRegistry 上记不出桶（实测 0 个），SLO 桶可读且能跨 tag 合并。
                .serviceLevelObjectives(Duration.ofMillis(1), Duration.ofMillis(5),
                        Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
                        Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500),
                        Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5),
                        Duration.ofSeconds(10))
                .register(target);
        for (long i = 0; i < count; i++) {
            timer.record(Duration.ofMillis(millis));
        }
    }

    @Test
    @DisplayName("5xx 率按 status 5xx 计数；p95/p99 从合并后的直方图桶里求")
    @SuppressWarnings("unchecked")
    void httpMetricsFollowTheDocumentedWindow() {
        record("200", "SUCCESS", 10, 50);
        record("500", "SERVER_ERROR", 5, 500);
        MetricsSnapshotCollector collector = new MetricsSnapshotCollector(
                registry, dataSourceProvider(null), contextWithExecutors(Map.of()), redisProvider(null));

        Map<String, Object> snapshot = collector.snapshot();
        Map<String, Object> http = (Map<String, Object>) snapshot.get("http");

        assertThat(http.get("total")).isEqualTo(15L);
        assertThat(http.get("total_scope")).isEqualTo("since_process_start");
        assertThat(http.get("server_errors")).isEqualTo(5L);
        assertThat((Double) http.get("server_error_rate")).isEqualTo(0.3333);
        assertThat(http.get("histogram_window")).isEqualTo("rolling_3650d");
        assertThat(http.get("histogram_window_total")).isEqualTo(15L);
        assertThat(http.get("histogram_samples")).isEqualTo(15L);
        assertThat((Double) http.get("p95_ms")).isNotNull().isBetween(250.0, 1000.0);
        assertThat((Double) http.get("p99_ms")).isNotNull().isGreaterThanOrEqualTo((Double) http.get("p95_ms"));
        List<Map<String, Object>> buckets = (List<Map<String, Object>>) http.get("histogram_buckets");
        assertThat(buckets).isNotEmpty();
        assertThat(buckets).anySatisfy(bucket -> {
            assertThat(bucket).containsKeys("le_ms", "cumulative_count");
            assertThat(((Number) bucket.get("le_ms")).doubleValue()).isGreaterThan(0);
            assertThat(((Number) bucket.get("cumulative_count")).longValue()).isBetween(1L, 15L);
        });
        assertThat(buckets.stream()
                .mapToLong(bucket -> ((Number) bucket.get("cumulative_count")).longValue())
                .max().orElse(0L)).isEqualTo(15L);
        assertThat(buckets.get(buckets.size() - 1))
                .containsEntry("le", "+Inf")
                .containsEntry("cumulative_count", 15L);
        assertThat(buckets.get(buckets.size() - 1).get("le_ms")).isNull();
        assertThat((List<String>) snapshot.get("missing")).doesNotContain("http.percentile_partial");
        assertThat(snapshot.get("window")).isEqualTo("process_lifetime");
        assertThat(snapshot.get("process_started_at")).isNotNull();
        assertThat(snapshot.get("completeness")).isEqualTo("partial");
    }

    @Test
    @DisplayName("部分 timer 没有 SLO 桶：分位分母只用进桶样本数，并标 percentile_partial")
    @SuppressWarnings("unchecked")
    void partialHistogramCoverageDoesNotFallBackToLastBucket() {
        record("200", "SUCCESS", 10, 50);
        Timer noSlo = Timer.builder("http.server.requests")
                .tag("status", "404").tag("outcome", "CLIENT_ERROR")
                .register(registry);
        noSlo.record(Duration.ofMillis(20));
        noSlo.record(Duration.ofMillis(30));
        MetricsSnapshotCollector collector = new MetricsSnapshotCollector(
                registry, dataSourceProvider(null), contextWithExecutors(Map.of()), redisProvider(null));

        Map<String, Object> snapshot = collector.snapshot();
        Map<String, Object> http = (Map<String, Object>) snapshot.get("http");

        assertThat(http.get("total")).isEqualTo(12L);
        assertThat(http.get("histogram_window_total")).isEqualTo(12L);
        assertThat(http.get("histogram_samples")).isEqualTo(10L);
        assertThat(http.get("p95_ms")).isEqualTo(50.0);
        List<Map<String, Object>> buckets = (List<Map<String, Object>>) http.get("histogram_buckets");
        assertThat(buckets.get(buckets.size() - 1)).containsEntry("le", "+Inf")
                .containsEntry("cumulative_count", 12L);
        assertThat((List<String>) snapshot.get("missing")).contains("http.percentile_partial");
    }

    @Test
    @DisplayName("Druid 连接池读数直接来自池自身")
    @SuppressWarnings("unchecked")
    void druidPoolStatsAreRead() throws Exception {
        DruidDataSource druid = mock(DruidDataSource.class);
        when(druid.getActiveCount()).thenReturn(3);
        when(druid.getPoolingCount()).thenReturn(6);
        when(druid.getMaxActive()).thenReturn(20);
        when(druid.getWaitThreadCount()).thenReturn(1);
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.unwrap(DruidDataSource.class)).thenReturn(druid);

        MetricsSnapshotCollector collector = new MetricsSnapshotCollector(
                registry, dataSourceProvider(dataSource), contextWithExecutors(Map.of()), redisProvider(null));

        Map<String, Object> datasource = (Map<String, Object>) collector.snapshot().get("datasource");
        assertThat(datasource.get("kind")).isEqualTo("druid");
        assertThat(datasource.get("active")).isEqualTo(3);
        assertThat(datasource.get("pooling")).isEqualTo(6);
        assertThat(datasource.get("max")).isEqualTo(20);
        assertThat(datasource.get("waiting")).isEqualTo(1);
        assertThat(datasource.get("completeness")).isEqualTo("complete");
    }

    @Test
    @DisplayName("容器里的线程池 bean 会出现在 executors 里；队列容量 = 已用 + 剩余")
    @SuppressWarnings("unchecked")
    void executorBeansAreReported() {
        pool = new ThreadPoolExecutor(2, 4, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(10));

        MetricsSnapshotCollector collector = new MetricsSnapshotCollector(
                registry, dataSourceProvider(null), contextWithExecutors(Map.of("opsExecutor", pool)), redisProvider(null));

        List<Map<String, Object>> executors =
                (List<Map<String, Object>>) collector.snapshot().get("executors");
        assertThat(executors).hasSize(1);
        assertThat(executors.get(0).get("name")).isEqualTo("opsExecutor");
        assertThat(executors.get(0).get("queue_capacity")).isEqualTo(10);
        assertThat(executors.get(0).get("queue_size")).isEqualTo(0);
    }

    @Test
    @DisplayName("缺项逐条写进 missing，不炸也不冒充 0：没 DataSource / 没线程池 / 没直方图")
    @SuppressWarnings("unchecked")
    void missingSectionsAreListed() {
        MetricsSnapshotCollector collector = new MetricsSnapshotCollector(
                registry, dataSourceProvider(null), contextWithExecutors(Map.of()), redisProvider(null));

        Map<String, Object> snapshot = collector.snapshot();

        assertThat((List<String>) snapshot.get("missing"))
                .contains("datasource", "executors", "mq", "redis", "http.p95_ms", "http.p99_ms");
        Map<String, Object> http = (Map<String, Object>) snapshot.get("http");
        assertThat(http.get("total")).isEqualTo(0L);
        assertThat(http.get("histogram_window_total")).isEqualTo(0L);
        assertThat(http.get("server_error_rate")).isNull();
        assertThat(http.get("p95_ms")).isNull();
        List<Map<String, Object>> buckets = (List<Map<String, Object>>) http.get("histogram_buckets");
        assertThat(buckets).hasSize(1);
        assertThat(buckets.get(0)).containsEntry("le", "+Inf")
                .containsEntry("cumulative_count", 0L);
        assertThat(snapshot.get("completeness")).isEqualTo("partial");
        assertThat((Map<String, Object>) snapshot.get("mq")).containsEntry("completeness", "missing");
    }

    @Test
    @DisplayName("跨 40 秒轮换边界和 60 秒采集间隔时窗口计数仍可相减")
    @SuppressWarnings("unchecked")
    void histogramWindowSurvivesOldRotationBoundary() {
        MockClock clock = new MockClock();
        SimpleMeterRegistry stableRegistry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
        try {
            stableRegistry.config().meterFilter(MetricsSnapshotCollector.httpHistogramWindowFilter());
            record(stableRegistry, "200", "SUCCESS", 2, 40);
            MetricsSnapshotCollector collector = new MetricsSnapshotCollector(
                    stableRegistry, dataSourceProvider(null), contextWithExecutors(Map.of()), redisProvider(null));
            Map<String, Object> first = (Map<String, Object>) collector.snapshot().get("http");

            clock.add(Duration.ofSeconds(40));
            record(stableRegistry, "200", "SUCCESS", 1, 60);
            Map<String, Object> second = (Map<String, Object>) collector.snapshot().get("http");

            clock.add(Duration.ofSeconds(60));
            Map<String, Object> third = (Map<String, Object>) collector.snapshot().get("http");

            assertThat(first.get("histogram_window_total")).isEqualTo(2L);
            assertThat(second.get("histogram_window_total")).isEqualTo(3L);
            assertThat(third.get("histogram_window_total")).isEqualTo(3L);
            assertThat(second.get("total")).isEqualTo(3L);
            assertThat(third.get("total")).isEqualTo(3L);
            assertThat(bucketCount(second, 100.0)).isEqualTo(3L);
            assertThat(bucketCount(third, 100.0)).isEqualTo(3L);
            assertThat(second.get("p99_ms")).isEqualTo(100.0);
            assertThat(third.get("p99_ms")).isEqualTo(100.0);
            assertThat((List<Map<String, Object>>) second.get("histogram_buckets"))
                    .last().satisfies(bucket -> {
                        assertThat(bucket).containsEntry("le", "+Inf")
                                .containsEntry("cumulative_count", 3L);
                    });
        } finally {
            stableRegistry.close();
        }
    }

    @SuppressWarnings("unchecked")
    private long bucketCount(Map<String, Object> http, double leMs) {
        return ((List<Map<String, Object>>) http.get("histogram_buckets")).stream()
                .filter(bucket -> bucket.get("le_ms") instanceof Number number
                        && number.doubleValue() == leMs)
                .mapToLong(bucket -> ((Number) bucket.get("cumulative_count")).longValue())
                .findFirst()
                .orElse(0L);
    }

    @Test
    @DisplayName("Redis 内存读数来自 INFO memory 与 CONFIG maxmemory，占比按字节相除")
    @SuppressWarnings("unchecked")
    void redisMemoryIsReadFromConnection() {
        StringRedisTemplate template = redisReturning(184_549_376L, 268_435_456L);
        MetricsSnapshotCollector collector = new MetricsSnapshotCollector(
                registry, dataSourceProvider(null), contextWithExecutors(Map.of()),
                redisProvider(template));

        Map<String, Object> snapshot = collector.snapshot();
        Map<String, Object> redis = (Map<String, Object>) snapshot.get("redis");

        assertThat(redis.get("completeness")).isEqualTo("complete");
        assertThat(redis.get("used_memory")).isEqualTo(184_549_376L);
        assertThat(redis.get("maxmemory")).isEqualTo(268_435_456L);
        assertThat(redis.get("utilization")).isEqualTo(0.6875);
        assertThat((List<String>) snapshot.get("missing")).doesNotContain("redis");
    }

    @Test
    @DisplayName("Redis 连不上或字段缺失时报 missing，不冒充 0")
    @SuppressWarnings("unchecked")
    void redisFailureAndMissingFieldsFailClosed() {
        StringRedisTemplate broken = mock(StringRedisTemplate.class);
        when(broken.execute(any(RedisCallback.class)))
                .thenThrow(new RedisConnectionFailureException("connection refused"));
        MetricsSnapshotCollector collector = new MetricsSnapshotCollector(
                registry, dataSourceProvider(null), contextWithExecutors(Map.of()),
                redisProvider(broken));

        Map<String, Object> snapshot = collector.snapshot();
        Map<String, Object> redis = (Map<String, Object>) snapshot.get("redis");
        assertThat(redis.get("completeness")).isEqualTo("missing");
        assertThat(redis).doesNotContainKey("used_memory");
        assertThat((List<String>) snapshot.get("missing")).contains("redis");

        StringRedisTemplate noLimit = redisReturning(1024L, 0L);
        MetricsSnapshotCollector noLimitCollector = new MetricsSnapshotCollector(
                registry, dataSourceProvider(null), contextWithExecutors(Map.of()),
                redisProvider(noLimit));
        Map<String, Object> noLimitSnapshot = noLimitCollector.snapshot();
        Map<String, Object> noLimitRedis = (Map<String, Object>) noLimitSnapshot.get("redis");
        assertThat(noLimitRedis.get("completeness")).isEqualTo("complete");
        assertThat(noLimitRedis.get("used_memory")).isEqualTo(1024L);
        assertThat(noLimitRedis.get("maxmemory")).isEqualTo(0L);
        assertThat(noLimitRedis.get("utilization")).isNull();
        assertThat((List<String>) noLimitSnapshot.get("missing")).contains("redis.utilization");
    }

    @Test
    @DisplayName("GC 读数来自 JVM 自身，至少有一组收集器")
    @SuppressWarnings("unchecked")
    void gcSnapshotIsAlwaysPresent() {
        MetricsSnapshotCollector collector = new MetricsSnapshotCollector(
                registry, dataSourceProvider(null), contextWithExecutors(Map.of()), redisProvider(null));

        Map<String, Object> gc = (Map<String, Object>) collector.snapshot().get("gc");
        assertThat(gc).containsKeys("collections", "collection_time_ms", "collectors");
        assertThat((List<Map<String, Object>>) gc.get("collectors")).isNotEmpty();
    }
}
