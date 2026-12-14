package com.dev.mall.common.cache;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleSupplier;
import java.util.function.Function;

/**
 * 共享的严格缓存读取组件：读缓存、缺失时带锁回源、空值标记、有效期抖动、回源名额、失效与指标。
 *
 * <p>不变量：
 * <ul>
 *   <li>同一键同时只有一个持有者能回源写缓存；锁用随机令牌标识，释放时用脚本比对令牌，
 *       只删自己那把。直接 {@code DEL} 会把别人续上的锁删掉，等于互斥失效。</li>
 *   <li>库里查不到也写一格空值标记（默认 60 秒），期间重复读不再打库；写侧变更用
 *       {@link #invalidate} 主动清掉，标记 TTL 只是兜底。</li>
 *   <li>正常值的有效期在基准值 ±10% 内随机，同批写入的键不会在同一秒集体过期。</li>
 *   <li>Redis 里只存文字 JSON（信封 {@link CacheEnvelope}），不写 Java 类名；读的时候按调用方
 *       给定的 {@code type} 还原，值坏了（解析不了）当作没命中并覆盖重建。</li>
 * </ul>
 *
 * <p>关键约束：
 * <ul>
 *   <li>「同时查库的名额」满了不拒绝请求：按没抢到锁的路径等，等满上限后直接查库并告警
 *       （2026-12-12 拍板 —— 登录身份读不到等于把人踢出去，而按编号查一条数据本身很轻）。</li>
 *   <li>事务里的失效必须等提交成功后再执行（{@link #invalidateAfterCommit}）：回滚不失效，
 *       否则读到的还是旧库值、缓存却已被清空，等于白清一次还放大回源。</li>
 *   <li>逻辑过期（{@link CacheScripts#versionedWrite()}）只交付脚本，本批不接业务数据。</li>
 * </ul>
 */
@Component
public class StrictCacheClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(StrictCacheClient.class);

    /** 新键前缀（拍板第 25 条）：{@code mall-dev:cache:<业务名>:<键>}，旧键不吃这套、自然过期。 */
    public static final String KEY_PREFIX = "mall-dev:cache:";

    private static final String LOCK_SUFFIX = ":lock";

    private final StringRedisTemplate template;
    private final CacheMetrics metrics;
    private final Clock clock;
    private final DoubleSupplier random;
    /** 不调 activateDefaultTyping：写进 Redis 的 JSON 不带 {@code @class} 之类的类名标记。 */
    private final ObjectMapper mapper = new ObjectMapper();
    /** 每个业务一个回源名额；键第一次用时按规格里的上限创建。 */
    private final ConcurrentHashMap<String, Semaphore> loadQuotas = new ConcurrentHashMap<>();
    /** 进程内单调递增的信封版本号；跨进程的版本守卫留给逻辑过期（R-P6）。 */
    private final AtomicInteger version = new AtomicInteger();

    @Autowired
    public StrictCacheClient(StringRedisTemplate template, ObjectProvider<MeterRegistry> registries) {
        this(template, new CacheMetrics(selectRegistry(registries)), Clock.systemUTC(),
                () -> ThreadLocalRandom.current().nextDouble());
    }

    /** 测试用：时钟与抖动用固定源，回源和过期都能被确定地拨动。 */
    StrictCacheClient(StringRedisTemplate template, CacheMetrics metrics, Clock clock, DoubleSupplier random) {
        this.template = template;
        this.metrics = metrics;
        this.clock = clock;
        this.random = random;
    }

    /**
     * 读缓存；没有就带锁回源并写回。库里也没有时返回 null，并写一格空值标记。
     *
     * <p>{@code loadId} 原样传给 {@code dbLoader}；键里虽然含编号，但组件不拆键取值 ——
     * 让调用方显式给参数，比从字符串解析主键可靠。
     */
    public <T> T getOrLoad(CacheSpec spec, String key, Long loadId, Class<T> type, Function<Long, T> dbLoader) {
        return read(spec, key, loadId, type, dbLoader).value();
    }

    /** 与 {@link #getOrLoad} 同一条链路，额外返回「这次是怎么拿到的」，供指标与告警分支使用。 */
    public <T> CacheOutcome<T> read(CacheSpec spec, String key, Long loadId, Class<T> type,
                                    Function<Long, T> dbLoader) {
        long startedAt = System.nanoTime();
        CacheOutcome<T> outcome = readInternal(spec, key, loadId, type, dbLoader);
        metrics.record(spec.bizName(), outcome.kind(), System.nanoTime() - startedAt);
        return outcome;
    }

    /** 让缓存立刻失效。锁不主动删：它自带 TTL，删了反而可能放进第二个回源者。 */
    public void invalidate(CacheSpec spec, String key) {
        template.delete(dataKey(spec, key));
    }

    /**
     * 在数据库事务里时，等事务提交成功后再失效；回滚不失效；没有事务就立刻失效。
     */
    public void invalidateAfterCommit(CacheSpec spec, String key) {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    invalidate(spec, key);
                }
            });
            return;
        }
        invalidate(spec, key);
    }

    private <T> CacheOutcome<T> readInternal(CacheSpec spec, String key, Long loadId, Class<T> type,
                                             Function<Long, T> dbLoader) {
        String redisKey = dataKey(spec, key);
        Parsed<T> parsed = parseCached(redisKey, type);
        if (parsed.hit) {
            return CacheOutcome.hit(parsed.value);
        }
        if (parsed.empty) {
            return CacheOutcome.empty();
        }

        String lockKey = redisKey + LOCK_SUFFIX;
        Semaphore quota = quota(spec);
        for (int round = 0; round < spec.waitRounds(); round++) {
            if (quota.tryAcquire()) {
                String token = UUID.randomUUID().toString();
                boolean locked = Boolean.TRUE.equals(
                        template.opsForValue().setIfAbsent(lockKey, token, Duration.ofSeconds(spec.lockTtlSeconds())));
                if (locked) {
                    try {
                        // 双检：排队期间前一个持锁者可能已经写好，不能再打一次库。
                        Parsed<T> again = parseCached(redisKey, type);
                        if (again.hit) {
                            return CacheOutcome.hit(again.value);
                        }
                        if (again.empty) {
                            return CacheOutcome.empty();
                        }
                        T loaded = dbLoader.apply(loadId);
                        long now = clock.millis();
                        if (loaded == null) {
                            write(redisKey, CacheEnvelope.empty(nextVersion(), now),
                                    Duration.ofSeconds(spec.nullTtlSeconds()));
                        } else {
                            write(redisKey, CacheEnvelope.present(nextVersion(), now, mapper.valueToTree(loaded)),
                                    Duration.ofSeconds(jitteredTtlSeconds(spec)));
                        }
                        return new CacheOutcome<>(loaded, CacheOutcome.Kind.REBUILT);
                    } finally {
                        releaseLock(lockKey, token);
                        quota.release();
                    }
                }
                quota.release();
            }
            if (round == spec.waitRounds() - 1) {
                break;
            }
            if (!sleep(spec.waitMillis())) {
                break;
            }
            Parsed<T> afterWait = parseCached(redisKey, type);
            if (afterWait.hit) {
                return new CacheOutcome<>(afterWait.value, CacheOutcome.Kind.WAITED);
            }
            if (afterWait.empty) {
                return CacheOutcome.empty();
            }
        }
        // 锁始终拿不到（或回源名额始终满）：直查库但不再写缓存，避免与持锁者竞争写旧值。
        LOGGER.warn("缓存回源兜底：业务={} 键={} 未取得重建资格，直接查库且不写缓存", spec.bizName(), key);
        return new CacheOutcome<>(dbLoader.apply(loadId), CacheOutcome.Kind.FALLBACK);
    }

    /**
     * 释放重建锁：脚本先比对令牌，只有自己的锁才删。
     * 锁已过期或已被别人持有都返回 0，不删、留给 TTL。
     */
    void releaseLock(String lockKey, String token) {
        try {
            template.execute(CacheScripts.releaseLock(), List.of(lockKey), token);
        } catch (RuntimeException e) {
            // 释放失败不打断读路径：锁有自己的 TTL，最坏是别的请求多等一轮。
            LOGGER.warn("释放缓存重建锁失败（锁会按 TTL 自灭）：{}", e.getClass().getSimpleName());
        }
    }

    /** 解析缓存值：命中 / 空值标记 / 未命中；解析不了的按未命中处理（随后会被重建覆盖）。 */
    private <T> Parsed<T> parseCached(String redisKey, Class<T> type) {
        String raw = template.opsForValue().get(redisKey);
        if (raw == null) {
            return Parsed.miss();
        }
        try {
            CacheEnvelope envelope = mapper.readValue(raw, CacheEnvelope.class);
            if (envelope.isEmptyMark()) {
                return Parsed.empty();
            }
            if (!envelope.isPresent() || envelope.d() == null) {
                return Parsed.miss();
            }
            JsonNode data = envelope.d();
            return Parsed.hit(mapper.treeToValue(data, type));
        } catch (Exception e) {
            LOGGER.warn("缓存值解析失败，按未命中处理：key={} reason={}", redisKey, e.getClass().getSimpleName());
            return Parsed.miss();
        }
    }

    private void write(String redisKey, CacheEnvelope envelope, Duration ttl) {
        try {
            template.opsForValue().set(redisKey, mapper.writeValueAsString(envelope), ttl);
        } catch (Exception e) {
            throw new IllegalStateException("缓存值序列化失败：" + redisKey, e);
        }
    }

    private long jitteredTtlSeconds(CacheSpec spec) {
        long base = spec.baseTtlSeconds();
        long jitter = Math.max(1L, base / 10);
        long offset = (long) Math.floor((random.getAsDouble() * 2.0 - 1.0) * jitter);
        return base + offset;
    }

    private int nextVersion() {
        return version.incrementAndGet();
    }

    private Semaphore quota(CacheSpec spec) {
        return loadQuotas.computeIfAbsent(spec.bizName(), name -> new Semaphore(spec.maxConcurrentLoads()));
    }

    private boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static String dataKey(CacheSpec spec, String key) {
        return KEY_PREFIX + spec.bizName() + ":" + key;
    }

    /**
     * Boot 会同时注册 compositeMeterRegistry 与具体 registry，且都不带 {@code @Primary}；
     * 只有绑到 composite，计数才会同时出现在 {@code /actuator/metrics} 与各导出器上。
     */
    private static MeterRegistry selectRegistry(ObjectProvider<MeterRegistry> registries) {
        return registries.orderedStream()
                .filter(CompositeMeterRegistry.class::isInstance)
                .findFirst()
                .orElseGet(registries::getIfAvailable);
    }

    /** 解析结果的三态；值只在命中时非空。 */
    private static final class Parsed<T> {
        final boolean hit;
        final boolean empty;
        final T value;

        private Parsed(boolean hit, boolean empty, T value) {
            this.hit = hit;
            this.empty = empty;
            this.value = value;
        }

        static <T> Parsed<T> hit(T value) {
            return new Parsed<>(true, false, value);
        }

        static <T> Parsed<T> empty() {
            return new Parsed<>(false, true, null);
        }

        static <T> Parsed<T> miss() {
            return new Parsed<>(false, false, null);
        }
    }
}
