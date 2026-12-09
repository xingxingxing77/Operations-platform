package com.dev.mall.component;

import com.alibaba.druid.pool.DruidDataSource;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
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

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private ThreadPoolExecutor pool;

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

    private void record(String status, String outcome, long count, long millis) {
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
                .register(registry);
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
                registry, dataSourceProvider(null), contextWithExecutors(Map.of()));

        Map<String, Object> snapshot = collector.snapshot();
        Map<String, Object> http = (Map<String, Object>) snapshot.get("http");

        assertThat(http.get("total")).isEqualTo(15L);
        assertThat(http.get("server_errors")).isEqualTo(5L);
        assertThat((Double) http.get("server_error_rate")).isEqualTo(0.3333);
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
        assertThat((List<String>) snapshot.get("missing")).doesNotContain("http.percentile_partial");
        assertThat(snapshot.get("window")).isEqualTo("since_start");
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
                registry, dataSourceProvider(null), contextWithExecutors(Map.of()));

        Map<String, Object> snapshot = collector.snapshot();
        Map<String, Object> http = (Map<String, Object>) snapshot.get("http");

        assertThat(http.get("total")).isEqualTo(12L);
        assertThat(http.get("histogram_samples")).isEqualTo(10L);
        assertThat(http.get("p95_ms")).isEqualTo(50.0);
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
                registry, dataSourceProvider(dataSource), contextWithExecutors(Map.of()));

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
                registry, dataSourceProvider(null), contextWithExecutors(Map.of("opsExecutor", pool)));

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
                registry, dataSourceProvider(null), contextWithExecutors(Map.of()));

        Map<String, Object> snapshot = collector.snapshot();

        assertThat((List<String>) snapshot.get("missing"))
                .contains("datasource", "executors", "mq", "http.p95_ms", "http.p99_ms");
        Map<String, Object> http = (Map<String, Object>) snapshot.get("http");
        assertThat(http.get("total")).isEqualTo(0L);
        assertThat(http.get("server_error_rate")).isNull();
        assertThat(http.get("p95_ms")).isNull();
        assertThat(snapshot.get("completeness")).isEqualTo("partial");
        assertThat((Map<String, Object>) snapshot.get("mq")).containsEntry("completeness", "missing");
    }

    @Test
    @DisplayName("GC 读数来自 JVM 自身，至少有一组收集器")
    @SuppressWarnings("unchecked")
    void gcSnapshotIsAlwaysPresent() {
        MetricsSnapshotCollector collector = new MetricsSnapshotCollector(
                registry, dataSourceProvider(null), contextWithExecutors(Map.of()));

        Map<String, Object> gc = (Map<String, Object>) collector.snapshot().get("gc");
        assertThat(gc).containsKeys("collections", "collection_time_ms", "collectors");
        assertThat((List<Map<String, Object>>) gc.get("collectors")).isNotEmpty();
    }
}
