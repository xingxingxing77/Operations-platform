package com.dev.mall.common.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 判据：{@link StrictCacheClient} 的严格读取与失效（对应开工清单 R-P1 的 ①~⑥、⑧~⑫）。
 *
 * <p>夹具说明：{@code StringRedisTemplate} 用 Mockito 应答器模拟一块带过期时间的内存 KV
 * （值、TTL、锁令牌全记录，时钟可拨），{@code dbLoader} 是计数 lambda —— 打了几次库是核心断言。
 * 「只删自己的锁」要真 Redis 执行 Lua，不在这层（⑦ 在 mall-admin 的 IT）。
 * 规则里的等待节奏在用例里调小（毫秒级），断言的是轮数与结果，不是真实等待时长。
 */
class StrictCacheClientTest {

    private static final String BIZ = "sample";
    private static final long BASE_TTL = 1000L;
    private static final String DATA_KEY = "mall-dev:cache:sample:7";
    private static final String LOCK_KEY = DATA_KEY + ":lock";

    private FakeRedis redis;
    private MutableClock clock;
    private StrictCacheClient client;
    private AtomicInteger dbCalls;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        redis = new FakeRedis(clock);
        dbCalls = new AtomicInteger();
        client = new StrictCacheClient(redis.template(), new CacheMetrics(null), clock,
                new Random(7)::nextDouble);
    }

    private CacheSpec spec() {
        return new CacheSpec(BIZ, BASE_TTL, 60L, 10L, 5L, 3, 32);
    }

    private Sample loader(long id) {
        dbCalls.incrementAndGet();
        return new Sample(id, "name-" + id);
    }

    /** 业务数据：故意用非 final 普通类 —— 带类名的旧转换器会给它写 {@code @class}，判据⑨才咬得住。 */
    static class Sample {
        private long id;
        private String name;

        Sample() {
        }

        Sample(long id, String name) {
            this.id = id;
            this.name = name;
        }

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Sample other)) {
                return false;
            }
            return id == other.id && java.util.Objects.equals(name, other.name);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(id, name);
        }
    }

    @Test
    @DisplayName("① 缓存有数据直接返回，不查库——阳性对照")
    void hitReturnsWithoutDb() {
        Sample first = client.getOrLoad(spec(), "7", 7L, Sample.class, this::loader);
        assertThat(first).isEqualTo(new Sample(7L, "name-7"));
        assertThat(dbCalls.get()).isEqualTo(1);
        assertThat(redis.get(LOCK_KEY)).as("重建完成后锁应已释放").isNull();

        dbCalls.set(0);
        Sample second = client.getOrLoad(spec(), "7", 7L, Sample.class, this::loader);
        assertThat(second).isEqualTo(first);
        assertThat(dbCalls.get()).as("命中不应再查库").isZero();
    }

    @Test
    @DisplayName("② 库里查不到写空值标记：连读两次只查一次库，标记 TTL 60 秒")
    void nullResultWritesEmptyMark() {
        assertThat(client.getOrLoad(spec(), "7", 7L, Sample.class, id -> {
            dbCalls.incrementAndGet();
            return null;
        })).isNull();
        assertThat(dbCalls.get()).isEqualTo(1);
        assertThat(redis.dataTtls()).as("空值标记 TTL 应为 60 秒").containsExactly(60L);

        assertThat(client.getOrLoad(spec(), "7", 7L, Sample.class, id -> {
            dbCalls.incrementAndGet();
            return null;
        })).isNull();
        assertThat(dbCalls.get()).as("标记命中不应再查库").isEqualTo(1);
    }

    @Test
    @DisplayName("③ 空值标记过期后恢复重建")
    void emptyMarkExpiresAndRebuilds() {
        client.getOrLoad(spec(), "7", 7L, Sample.class, id -> {
            dbCalls.incrementAndGet();
            return null;
        });
        assertThat(dbCalls.get()).isEqualTo(1);

        clock.advanceMillis(61_000L);
        client.getOrLoad(spec(), "7", 7L, Sample.class, this::loader);
        assertThat(dbCalls.get()).as("标记过期后应重新查库").isEqualTo(2);
    }

    @Test
    @DisplayName("④ 有效期在基准上下 10% 内，且每次不一样")
    void ttlIsJitteredWithinTenPercent() {
        for (int round = 0; round < 50; round++) {
            redis.delete(DATA_KEY);
            client.getOrLoad(spec(), "7", 7L, Sample.class, this::loader);
        }
        long jitter = BASE_TTL / 10;
        assertThat(redis.dataTtls()).hasSize(50)
                .allSatisfy(ttl -> assertThat(ttl).isBetween(BASE_TTL - jitter, BASE_TTL + jitter));
        assertThat(new HashSet<>(redis.dataTtls())).as("TTL 不应恒定（摘掉抖动时此断言红）")
                .hasSizeGreaterThan(1);
    }

    @Test
    @DisplayName("⑤(a) 锁被别人占着：等待期间读到别人重建的结果，查库 0 次")
    void waitsForOthersRebuild() {
        String raw = warmRaw();
        redis.clear();
        redis.putRaw(LOCK_KEY, "other-token", 10_000L);
        // 等待期的第一次读未命中后，「别人」刚好写完：模拟等待期间他人完成重建
        redis.onMissOnce(DATA_KEY, () -> redis.putRaw(DATA_KEY, raw, 10_000L));

        CacheOutcome<Sample> outcome = client.read(spec(), "7", 7L, Sample.class, this::loader);

        assertThat(outcome.kind()).isEqualTo(CacheOutcome.Kind.WAITED);
        assertThat(outcome.value()).isEqualTo(new Sample(7L, "name-7"));
        assertThat(dbCalls.get()).as("等到别人的结果就不该查库").isZero();
    }

    @Test
    @DisplayName("⑤(b) 等到锁后先双检：缓存已经有值就不再查库")
    void doubleChecksAfterAcquiringLock() {
        String raw = warmRaw();
        redis.clear();
        // 第一次读未命中后「别人」写好，但锁空着 ⇒ 自己拿锁后双检应看到已写入的值
        redis.onMissOnce(DATA_KEY, () -> redis.putRaw(DATA_KEY, raw, 10_000L));

        CacheOutcome<Sample> outcome = client.read(spec(), "7", 7L, Sample.class, this::loader);

        assertThat(outcome.value()).isEqualTo(new Sample(7L, "name-7"));
        assertThat(dbCalls.get()).as("拿到锁后双检命中，不应查库").isZero();
    }

    @Test
    @DisplayName("⑥ 锁一直不释放：等满上限后直接查库并告警，但不写缓存")
    void fallsBackWithoutWritingWhenLockNeverFrees() {
        redis.putRaw(LOCK_KEY, "other-token", 10_000L);

        CacheOutcome<Sample> outcome = client.read(spec(), "7", 7L, Sample.class, this::loader);

        assertThat(outcome.kind()).isEqualTo(CacheOutcome.Kind.FALLBACK);
        assertThat(outcome.value()).isEqualTo(new Sample(7L, "name-7"));
        assertThat(dbCalls.get()).isEqualTo(1);
        assertThat(redis.get(DATA_KEY)).as("兜底查库不得写缓存").isNull();
    }

    @Test
    @DisplayName("⑥ 同时查库的名额满了也一样：等待后兜底直查库、不写缓存")
    void fallsBackWithoutWritingWhenQuotaIsFull() throws Exception {
        CacheSpec single = new CacheSpec("quota", BASE_TTL, 60L, 10L, 5L, 2, 1);
        String occupiedKey = "mall-dev:cache:quota:1";
        CountDownLatch inLoader = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            pool.execute(() -> client.getOrLoad(single, "1", 1L, Sample.class, id -> {
                dbCalls.incrementAndGet();
                inLoader.countDown();
                await(release);
                return new Sample(1L, "occupied");
            }));
            assertThat(inLoader.await(5, TimeUnit.SECONDS)).isTrue();

            CacheOutcome<Sample> outcome = client.read(single, "2", 2L, Sample.class, this::loader);

            assertThat(outcome.kind()).isEqualTo(CacheOutcome.Kind.FALLBACK);
            assertThat(redis.get("mall-dev:cache:quota:2")).as("名额满时兜底也不写缓存").isNull();

            release.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            assertThat(redis.get(occupiedKey)).as("占着名额的请求照常写自己的键").isNotNull();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("⑧ 同一业务 40 个键一起未命中：同时查库的峰值不超过 32")
    void concurrentLoadsNeverExceedQuota() throws Exception {
        int keys = 40;
        CacheSpec bulk = new CacheSpec("bulk", BASE_TTL, 60L, 10L, 10L, 10, 32);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(keys);
        ExecutorService pool = Executors.newFixedThreadPool(keys);
        try {
            for (int i = 0; i < keys; i++) {
                long id = i;
                pool.execute(() -> {
                    try {
                        start.await();
                        client.getOrLoad(bulk, String.valueOf(id), id, Sample.class, key -> {
                            int now = running.incrementAndGet();
                            peak.accumulateAndGet(now, Math::max);
                            try {
                                Thread.sleep(30L);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            running.decrementAndGet();
                            return new Sample(key, "bulk");
                        });
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(20, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(peak.get()).as("同时在跑的查库数不得超过名额上限").isLessThanOrEqualTo(32);
        assertThat(peak.get()).as("40 个键里至少应跑满过名额（阳性对照）").isEqualTo(32);
    }

    @Test
    @DisplayName("⑨ Redis 里不出现 Java 类名：写进去的是信封 JSON，不含 @class / 类名数组")
    void storedValueHasNoJavaClassNames() {
        client.getOrLoad(spec(), "7", 7L, Sample.class, this::loader);

        String raw = redis.get(DATA_KEY);
        assertThat(raw).startsWith("{\"v\":");
        assertThat(raw).doesNotContain("@class", "[\"java.", "[\"com.dev.mall.");
        assertThat(raw).contains("\"id\"", "\"name\"");
    }

    @Test
    @DisplayName("⑩ 事务提交之后才失效：提交前还在，提交后没了，回滚不清")
    void invalidationWaitsForCommit() {
        client.getOrLoad(spec(), "7", 7L, Sample.class, this::loader);
        assertThat(redis.get(DATA_KEY)).isNotNull();

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            client.invalidateAfterCommit(spec(), "7");
            assertThat(redis.get(DATA_KEY)).as("提交前不得失效").isNotNull();
            List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
            assertThat(syncs).hasSize(1);
            syncs.get(0).afterCommit();
            assertThat(redis.get(DATA_KEY)).as("提交后应失效").isNull();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        // 回滚分支：只触发回滚回调，缓存必须原样保留
        client.getOrLoad(spec(), "7", 7L, Sample.class, this::loader);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            client.invalidateAfterCommit(spec(), "7");
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            assertThat(redis.get(DATA_KEY)).as("回滚不应清缓存").isNotNull();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    @DisplayName("⑪ 指标只带业务名与结果类别，不带键名或编号；计时也在")
    void metricsTagsContainOnlyBizAndResult() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StrictCacheClient metered = new StrictCacheClient(redis.template(), new CacheMetrics(registry), clock,
                new Random(7)::nextDouble);
        metered.getOrLoad(spec(), "7", 7L, Sample.class, this::loader);

        Counter counter = registry.find(CacheMetrics.LOAD_METRIC).counter();
        assertThat(counter).isNotNull();
        Set<String> tagKeys = counter.getId().getTags().stream().map(Tag::getKey).collect(java.util.stream.Collectors.toSet());
        assertThat(tagKeys).containsExactlyInAnyOrder("biz", "result");
        assertThat(counter.getId().getTag("biz")).isEqualTo(BIZ);
        assertThat(counter.getId().getTags()).allSatisfy(tag ->
                assertThat(tag.getValue()).as("标签值不得含键名或编号").doesNotContain("7", ":", "sample:7"));

        Timer timer = registry.find(CacheMetrics.DURATION_METRIC).timer();
        assertThat(timer).as("每个业务应有一条耗时指标").isNotNull();
        assertThat(timer.getId().getTag("biz")).isEqualTo(BIZ);
    }

    @Test
    @DisplayName("⑫ 值坏了当作没有：解析失败按未命中处理，查库后覆盖成新值")
    void corruptedValueIsTreatedAsMiss() {
        redis.putRaw(DATA_KEY, "not-a-json", 10_000L);

        CacheOutcome<Sample> outcome = client.read(spec(), "7", 7L, Sample.class, this::loader);

        assertThat(outcome.kind()).isEqualTo(CacheOutcome.Kind.REBUILT);
        assertThat(dbCalls.get()).isEqualTo(1);
        assertThat(redis.get(DATA_KEY)).startsWith("{\"v\":");
    }

    /** 先正常写一次，取回组件自己序列化出的原始串，供「别人重建」用例复用。 */
    private String warmRaw() {
        client.getOrLoad(spec(), "7", 7L, Sample.class, this::loader);
        String raw = redis.get(DATA_KEY);
        dbCalls.set(0);
        return raw;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 带过期时间的内存 KV；时钟拨过就当作过期。 */
    private static final class FakeRedis {

        private final Map<String, Entry> store = new HashMap<>();
        private final List<Long> dataTtls = new ArrayList<>();
        private final Map<String, Runnable> onMiss = new HashMap<>();
        private final MutableClock clock;
        private final StringRedisTemplate template;

        FakeRedis(MutableClock clock) {
            this.clock = clock;
            this.template = mockTemplate();
        }

        StringRedisTemplate template() {
            return template;
        }

        List<Long> dataTtls() {
            return dataTtls;
        }

        void onMissOnce(String key, Runnable action) {
            onMiss.put(key, action);
        }

        void putRaw(String key, String value, long ttlMillis) {
            store.put(key, new Entry(value, clock.millis() + ttlMillis));
        }

        String get(String key) {
            Entry entry = store.get(key);
            if (entry == null) {
                Runnable action = onMiss.remove(key);
                if (action != null) {
                    action.run();
                }
                return null;
            }
            if (clock.millis() >= entry.expireAt) {
                store.remove(key);
                return null;
            }
            return entry.value;
        }

        void delete(String key) {
            store.remove(key);
        }

        void clear() {
            store.clear();
            dataTtls.clear();
        }

        private void set(String key, String value, Duration ttl) {
            store.put(key, new Entry(value, clock.millis() + ttl.toMillis()));
            if (key.startsWith("mall-dev:cache:sample:") && !key.endsWith(":lock")) {
                dataTtls.add(ttl.toSeconds());
            }
        }

        private boolean setIfAbsent(String key, String value, Duration ttl) {
            if (get(key) != null) {
                return false;
            }
            set(key, value, ttl);
            return true;
        }

        private Long execute(RedisScript<?> script, List<String> keys, Object[] args) {
            if (script == CacheScripts.releaseLock()) {
                String current = get(keys.get(0));
                if (current != null && current.equals(String.valueOf(args[0]))) {
                    store.remove(keys.get(0));
                    return 1L;
                }
                return 0L;
            }
            return 0L;
        }

        @SuppressWarnings("unchecked")
        private StringRedisTemplate mockTemplate() {
            StringRedisTemplate template = Mockito.mock(StringRedisTemplate.class);
            ValueOperations<String, String> ops = Mockito.mock(ValueOperations.class);
            Mockito.when(template.opsForValue()).thenReturn(ops);
            Mockito.when(ops.get(Mockito.anyString())).thenAnswer(inv -> get(inv.getArgument(0)));
            Mockito.doAnswer(inv -> {
                set(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
                return null;
            }).when(ops).set(Mockito.anyString(), Mockito.anyString(), Mockito.any(Duration.class));
            Mockito.when(ops.setIfAbsent(Mockito.anyString(), Mockito.anyString(), Mockito.any(Duration.class)))
                    .thenAnswer(inv -> setIfAbsent(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)));
            Mockito.when(template.delete(Mockito.anyString())).thenAnswer(inv -> {
                delete(inv.getArgument(0));
                return Boolean.TRUE;
            });
            Mockito.when(template.execute(Mockito.any(RedisScript.class), Mockito.anyList(), Mockito.any()))
                    .thenAnswer(inv -> {
                        // Mockito 把可变参数摊平放在 getArguments() 里：第 3 项起才是脚本参数
                        Object[] raw = inv.getArguments();
                        Object[] scriptArgs = raw.length > 2
                                ? java.util.Arrays.copyOfRange(raw, 2, raw.length) : new Object[0];
                        return execute(inv.getArgument(0), inv.getArgument(1), scriptArgs);
                    });
            return template;
        }

        private record Entry(String value, long expireAt) {
        }
    }

    /** 可拨的时钟：信封时间与过期判断都跟着它走。 */
    private static final class MutableClock extends Clock {

        private long now = 1_700_000_000_000L;

        void advanceMillis(long millis) {
            now += millis;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(now);
        }

        @Override
        public long millis() {
            return now;
        }
    }
}
