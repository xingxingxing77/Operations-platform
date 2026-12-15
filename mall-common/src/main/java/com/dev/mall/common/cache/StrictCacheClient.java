package com.dev.mall.common.cache;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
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
 *   <li>「同时查库的名额」只约束"抢到锁的回源"这一路；名额满了不拒绝请求：按没抢到锁的路径等，
 *       等满上限后直接查库并告警（2026-12-12 拍板 —— 登录身份读不到等于把人踢出去，而按编号查
 *       一条数据本身很轻）。⚠️ 兜底直查库不占名额，库表变慢、兜底请求堆积时实际并发查库数会超过上限。</li>
 *   <li>事务里的失效必须等提交成功后再执行（{@link #invalidateAfterCommit}）：回滚不失效，
 *       否则读到的还是旧库值、缓存却已被清空，等于白清一次还放大回源。注意它只缩小竞态窗口，
 *       不能消除"读线程查完库 → 写侧失效 → 读线程把旧值写回"这一窗口（约一次主键查询）；
 *       彻底堵靠版本号（R-P6）。</li>
 *   <li>逻辑过期（{@link #readDisplay}）只给展示类数据用：读旧值立刻返回并安排一次后台刷新，
 *       写回带版本比较、失效原子加版本号、物理过期有上限（默认 24 小时）；身份/权限/库存/订单/支付类
 *       ⛔ 不得使用（{@link CacheSpec#of} 的规格调本方法会抛参数异常）。本组件只交能力，不接业务数据。</li>
 * </ul>
 *
 * <p>只在类路径上同时有 Redis 与 Spring 事务包时才注册：{@code mall-auth} 在 pom 里排除了 Redis 依赖，
 * 无条件注册会让它的容器启动直接失败（{@code NoClassDefFoundError}，报错信息与缓存无关，很难排查）。
 */
@Component
@ConditionalOnClass({StringRedisTemplate.class, TransactionSynchronization.class})
public class StrictCacheClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(StrictCacheClient.class);

    /** 新键前缀（2026-12-12 拍板"换新键前缀"）：{@code mall-dev:cache:<业务名>:<键>}，旧键不吃这套、自然过期。 */
    public static final String KEY_PREFIX = "mall-dev:cache:";

    private static final String LOCK_SUFFIX = ":lock";
    private static final String REFRESH_LOCK_SUFFIX = ":refresh:lock";
    private static final String VERSION_GUARD_SUFFIX = ":ver";

    private final StringRedisTemplate template;
    private final CacheMetrics metrics;
    private final Clock clock;
    private final DoubleSupplier random;
    private final Executor refreshExecutor;
    private final boolean staleReadEnabled;
    private final boolean ownsRefreshExecutor;
    /** 进程内去重：同一键同时只排一个后台刷新任务（跨实例再由 Redis 刷新锁兜住）。 */
    private final Set<String> inFlightRefreshes = ConcurrentHashMap.newKeySet();
    /**
     * 不调 activateDefaultTyping：写进 Redis 的 JSON 不带 {@code @class} 之类的类名标记。
     * 自动注册类路径上的模块（jsr310 等），否则 {@code LocalDateTime} 这类字段序列化直接抛异常；
     * 时间统一写 ISO 字符串，Redis 里可读。
     */
    private final ObjectMapper mapper = JsonMapper.builder()
            .findAndAddModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();
    /** 每个业务一个回源名额；键第一次用时按规格里的上限创建。 */
    private final ConcurrentHashMap<String, Semaphore> loadQuotas = new ConcurrentHashMap<>();
    /** 进程内单调递增的信封版本号；跨进程的版本守卫留给逻辑过期（R-P6）。 */
    private final AtomicInteger version = new AtomicInteger();

    @Autowired
    public StrictCacheClient(StringRedisTemplate template, ObjectProvider<MeterRegistry> registries,
                             @Value("${mall.cache.stale-enabled:true}") boolean staleReadEnabled) {
        this(template, new CacheMetrics(selectRegistry(registries)), Clock.systemUTC(),
                () -> ThreadLocalRandom.current().nextDouble(), defaultRefreshExecutor(), staleReadEnabled, true);
    }

    /** 测试用：时钟与抖动用固定源，回源和过期都能被确定地拨动；后台刷新在同一线程直接执行。 */
    StrictCacheClient(StringRedisTemplate template, CacheMetrics metrics, Clock clock, DoubleSupplier random) {
        this(template, metrics, clock, random, Runnable::run, true, false);
    }

    /** 测试用：可注入后台刷新执行器（手动排队）与「返回旧值」总开关。 */
    StrictCacheClient(StringRedisTemplate template, CacheMetrics metrics, Clock clock, DoubleSupplier random,
                      Executor refreshExecutor, boolean staleReadEnabled) {
        this(template, metrics, clock, random, refreshExecutor, staleReadEnabled, false);
    }

    private StrictCacheClient(StringRedisTemplate template, CacheMetrics metrics, Clock clock,
                              DoubleSupplier random, Executor refreshExecutor, boolean staleReadEnabled,
                              boolean ownsRefreshExecutor) {
        this.template = template;
        this.metrics = metrics;
        this.clock = clock;
        this.random = random;
        this.refreshExecutor = refreshExecutor;
        this.staleReadEnabled = staleReadEnabled;
        this.ownsRefreshExecutor = ownsRefreshExecutor;
    }

    /** 后台刷新固定 2 线程、排队上限 256；满了由 AbortPolicy 抛出，调用方记失败并告警。 */
    private static Executor defaultRefreshExecutor() {
        ThreadFactory threads = runnable -> {
            Thread thread = new Thread(runnable, "cache-refresh");
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(256), threads, new ThreadPoolExecutor.AbortPolicy());
    }

    @PreDestroy
    void shutdownRefreshExecutor() {
        if (ownsRefreshExecutor && refreshExecutor instanceof ThreadPoolExecutor pool) {
            pool.shutdownNow();
        }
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

    /**
     * 逻辑过期读取（R-P6，只给展示类）：新鲜期内直接返回；过了新鲜截止但仍未到最晚时间，
     * 返回旧值并在后台安排一次刷新；超过最晚时间按严格重建。⛔ 身份/权限/库存/订单/支付类规格
     * 调本方法会抛 {@link IllegalArgumentException}。
     */
    public <T extends DisplayCacheValue> T getOrLoadDisplay(CacheSpec spec, String key, Long loadId,
                                                            Class<T> type, Function<Long, T> dbLoader) {
        return readDisplay(spec, key, loadId, type, dbLoader).value();
    }

    /** 与 {@link #getOrLoadDisplay} 同一条链路，额外返回「这次是怎么拿到的」（旧值来路为 {@link CacheOutcome.Kind#STALE}）。 */
    public <T extends DisplayCacheValue> CacheOutcome<T> readDisplay(CacheSpec spec, String key, Long loadId,
                                                                     Class<T> type, Function<Long, T> dbLoader) {
        if (!spec.allowStale()) {
            throw new IllegalArgumentException("该缓存规格不允许逻辑过期返回旧值：" + spec.bizName());
        }
        long startedAt = System.nanoTime();
        CacheOutcome<T> outcome = readDisplayInternal(spec, key, loadId, type, dbLoader);
        metrics.record(spec.bizName(), outcome.kind(), System.nanoTime() - startedAt);
        return outcome;
    }

    /** 让缓存立刻失效。锁不主动删：它自带 TTL，删了反而可能放进第二个回源者。 */
    public void invalidate(CacheSpec spec, String key) {
        String redisKey = dataKey(spec, key);
        if (!spec.allowStale()) {
            template.delete(redisKey);
            return;
        }
        // 逻辑过期要原子地删数据键并把版本守卫加一：刷新中的任务写回时发现版本变了会放弃。
        template.execute(CacheScripts.invalidateWithVersion(),
                List.of(redisKey, guardKey(redisKey)),
                String.valueOf(Math.max(1000L, spec.maxStaleSeconds() * 1000L)));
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
                boolean locked = false;
                try {
                    // 抢锁也必须在 try 里：Redis 抖动时这句会抛异常，finally 必须把名额还回去，
                    // 否则这个业务此后每个请求都走兜底、缓存再也不重建（直到进程重启）。
                    locked = Boolean.TRUE.equals(
                            template.opsForValue().setIfAbsent(lockKey, token, Duration.ofSeconds(spec.lockTtlSeconds())));
                    if (locked) {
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
                        write(redisKey, now, loaded, spec);
                        return new CacheOutcome<>(loaded, CacheOutcome.Kind.REBUILT);
                    }
                } finally {
                    if (locked) {
                        releaseLock(lockKey, token);
                    }
                    quota.release();
                }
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

    private <T extends DisplayCacheValue> CacheOutcome<T> readDisplayInternal(
            CacheSpec spec, String key, Long loadId, Class<T> type, Function<Long, T> dbLoader) {
        String redisKey = dataKey(spec, key);
        Parsed<T> parsed = parseLogicalCached(redisKey, spec, type);
        long now = clock.millis();
        if (parsed.empty) {
            return CacheOutcome.empty();
        }
        if (parsed.hit) {
            if (now < parsed.freshUntil) {
                return CacheOutcome.hit(parsed.value);
            }
            if (now < parsed.latestUntil) {
                if (staleReadEnabled) {
                    scheduleRefresh(spec, key, redisKey, loadId, type, dbLoader);
                    return new CacheOutcome<>(parsed.value, CacheOutcome.Kind.STALE);
                }
                // 总开关关掉「返回旧值」：不返回过期值，走下面的严格重建。
            } else {
                LOGGER.warn("缓存逻辑过期超过最晚时间，按严格重建：业务={} 键={}",
                        spec.bizName(), key);
            }
        }
        return rebuildLogical(spec, key, redisKey, loadId, type, dbLoader);
    }

    private <T extends DisplayCacheValue> CacheOutcome<T> rebuildLogical(
            CacheSpec spec, String key, String redisKey, Long loadId, Class<T> type,
            Function<Long, T> dbLoader) {
        String lockKey = redisKey + LOCK_SUFFIX;
        Semaphore quota = quota(spec);
        for (int round = 0; round < spec.waitRounds(); round++) {
            if (quota.tryAcquire()) {
                String token = UUID.randomUUID().toString();
                boolean locked = false;
                try {
                    locked = Boolean.TRUE.equals(template.opsForValue().setIfAbsent(
                            lockKey, token, Duration.ofSeconds(spec.lockTtlSeconds())));
                    if (locked) {
                        Parsed<T> again = parseLogicalCached(redisKey, spec, type);
                        long now = clock.millis();
                        if (again.hit && now < again.freshUntil) {
                            return CacheOutcome.hit(again.value);
                        }
                        if (again.empty) {
                            return CacheOutcome.empty();
                        }
                        T loaded = dbLoader.apply(loadId);
                        writeLogical(redisKey, clock.millis(), loaded, spec);
                        return new CacheOutcome<>(loaded, CacheOutcome.Kind.REBUILT);
                    }
                } finally {
                    if (locked) {
                        releaseLock(lockKey, token);
                    }
                    quota.release();
                }
            }
            if (round == spec.waitRounds() - 1) {
                break;
            }
            if (!sleep(spec.waitMillis())) {
                break;
            }
            Parsed<T> afterWait = parseLogicalCached(redisKey, spec, type);
            if (afterWait.empty) {
                return CacheOutcome.empty();
            }
            if (afterWait.hit && clock.millis() < afterWait.freshUntil) {
                return new CacheOutcome<>(afterWait.value, CacheOutcome.Kind.WAITED);
            }
        }
        LOGGER.warn("缓存回源兜底：业务={} 键={} 未取得重建资格，直接查库且不写缓存", spec.bizName(), key);
        return new CacheOutcome<>(dbLoader.apply(loadId), CacheOutcome.Kind.FALLBACK);
    }

    private <T extends DisplayCacheValue> void scheduleRefresh(
            CacheSpec spec, String key, String redisKey, Long loadId, Class<T> type,
            Function<Long, T> dbLoader) {
        if (!inFlightRefreshes.add(redisKey)) {
            return;
        }
        // 刷新开始时的版本在排队时就记下：排队期间发生失效也要让这次刷新写回被放弃。
        long startVersion = guardVersion(guardKey(redisKey));
        Runnable task = () -> {
            try {
                refreshLogical(spec, key, redisKey, loadId, type, dbLoader, startVersion);
            } finally {
                inFlightRefreshes.remove(redisKey);
            }
        };
        try {
            refreshExecutor.execute(task);
        } catch (RuntimeException e) {
            inFlightRefreshes.remove(redisKey);
            metrics.recordRefresh(spec.bizName(), false);
            LOGGER.error("缓存后台刷新排队失败（队列已满或执行器异常）：业务={} 键={} reason={}",
                    spec.bizName(), key, e.getClass().getSimpleName());
        }
    }

    private <T extends DisplayCacheValue> void refreshLogical(
            CacheSpec spec, String key, String redisKey, Long loadId, Class<T> type,
            Function<Long, T> dbLoader, long startVersion) {
        String refreshLockKey = redisKey + REFRESH_LOCK_SUFFIX;
        String token = UUID.randomUUID().toString();
        boolean locked = false;
        try {
            locked = Boolean.TRUE.equals(template.opsForValue().setIfAbsent(
                    refreshLockKey, token, Duration.ofSeconds(spec.lockTtlSeconds())));
            if (!locked) {
                return;
            }
            T loaded = dbLoader.apply(loadId);
            long now = clock.millis();
            String raw = logicalJson(now, loaded, spec);
            long ttlMillis = logicalTtlMillis(loaded, spec);
            Long written = template.execute(CacheScripts.versionedWrite(),
                    List.of(redisKey, guardKey(redisKey)),
                    String.valueOf(startVersion), raw, String.valueOf(ttlMillis));
            if (written == null || written != 1L) {
                LOGGER.warn("缓存后台刷新结果被放弃（刷新期间发生失效）：业务={} 键={}",
                        spec.bizName(), key);
                return;
            }
            metrics.recordRefresh(spec.bizName(), true);
        } catch (Exception e) {
            metrics.recordRefresh(spec.bizName(), false);
            LOGGER.error("缓存后台刷新失败（下次读会再排队，最晚物理过期兜底）：业务={} 键={} reason={}",
                    spec.bizName(), key, e.getClass().getSimpleName());
        } finally {
            if (locked) {
                releaseLock(refreshLockKey, token);
            }
        }
    }

    private long guardVersion(String guardKey) {
        String raw = template.opsForValue().get(guardKey);
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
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

    /** 逻辑过期读取的解析：除命中/空标记/未命中外，还校验信封里的时间窗口是否是坏值。 */
    private <T extends DisplayCacheValue> Parsed<T> parseLogicalCached(String redisKey, CacheSpec spec,
                                                                       Class<T> type) {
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
            long baseMillis = spec.baseTtlSeconds() * 1000L;
            long freshWindow = envelope.f() - envelope.w();
            long latestWindow = envelope.h() - envelope.w();
            if (freshWindow < baseMillis / 2 || freshWindow > baseMillis * 2
                    || envelope.h() < envelope.f()
                    || latestWindow > spec.maxStaleSeconds() * 1000L) {
                LOGGER.warn("缓存信封时间窗口不合法，按未命中处理：key={}", redisKey);
                return Parsed.miss();
            }
            T value = mapper.treeToValue(envelope.d(), type);
            return Parsed.logicalHit(value, envelope.f(), envelope.h());
        } catch (Exception e) {
            LOGGER.warn("缓存值解析失败，按未命中处理：key={} reason={}", redisKey, e.getClass().getSimpleName());
            return Parsed.miss();
        }
    }

    /** 逻辑过期的写回（首次未命中或总开关关掉返回旧值时的严格重建）：TTL = 最晚时间差。 */
    private void writeLogical(String redisKey, long now, Object value, CacheSpec spec) {
        try {
            String raw = logicalJson(now, value, spec);
            long ttlMillis = logicalTtlMillis(value, spec);
            template.opsForValue().set(redisKey, raw, Duration.ofMillis(ttlMillis));
        } catch (Exception e) {
            LOGGER.warn("缓存写入失败（本次读照常返回，下次再重建）：key={} reason={}",
                    redisKey, e.getClass().getSimpleName());
        }
    }

    private String logicalJson(long now, Object value, CacheSpec spec) throws Exception {
        if (value == null) {
            return mapper.writeValueAsString(CacheEnvelope.empty(nextVersion(), now));
        }
        long freshUntil = now + spec.baseTtlSeconds() * 1000L;
        long latestUntil = now + spec.maxStaleSeconds() * 1000L;
        CacheEnvelope envelope = CacheEnvelope.display(nextVersion(), now, freshUntil, latestUntil,
                mapper.valueToTree(value));
        return mapper.writeValueAsString(envelope);
    }

    private static long logicalTtlMillis(Object value, CacheSpec spec) {
        return value == null
                ? spec.nullTtlSeconds() * 1000L
                : spec.maxStaleSeconds() * 1000L;
    }

    /**
     * 写回缓存。序列化与写入都算「尽力而为」：失败只记日志，读请求照常返回查到的值。
     * 序列化也放进 try，是因为业务类型不受支持时 {@code valueToTree} 同样会抛——不能只兜 Redis 写入失败。
     */
    private void write(String redisKey, long now, Object value, CacheSpec spec) {
        try {
            CacheEnvelope envelope = value == null
                    ? CacheEnvelope.empty(nextVersion(), now)
                    : CacheEnvelope.present(nextVersion(), now, mapper.valueToTree(value));
            Duration ttl = Duration.ofSeconds(value == null
                    ? spec.nullTtlSeconds() : jitteredTtlSeconds(spec));
            template.opsForValue().set(redisKey, mapper.writeValueAsString(envelope), ttl);
        } catch (Exception e) {
            LOGGER.warn("缓存写入失败（本次读照常返回，下次再重建）：key={} reason={}",
                    redisKey, e.getClass().getSimpleName());
        }
    }

    private long jitteredTtlSeconds(CacheSpec spec) {
        long base = spec.baseTtlSeconds();
        long jitter = Math.max(1L, base / 10);
        long offset = (long) Math.floor((random.getAsDouble() * 2.0 - 1.0) * jitter);
        // 基准只有 1 秒时可能算出 0；Redis 的「秒级过期」收到 0 会直接报错，兜到 1 秒。
        return Math.max(1L, base + offset);
    }

    private int nextVersion() {
        return version.incrementAndGet();
    }

    /** 每个业务名一个回源名额；同一业务名换用别的上限规格时，沿用第一次创建的，后面这项静默不生效。 */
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

    private static String guardKey(String redisKey) {
        return redisKey + VERSION_GUARD_SUFFIX;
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

    /** 解析结果的三态；值只在命中时非空。逻辑过期命中额外带信封里的新鲜截止与最晚时间。 */
    private static final class Parsed<T> {
        final boolean hit;
        final boolean empty;
        final T value;
        final long freshUntil;
        final long latestUntil;

        private Parsed(boolean hit, boolean empty, T value, long freshUntil, long latestUntil) {
            this.hit = hit;
            this.empty = empty;
            this.value = value;
            this.freshUntil = freshUntil;
            this.latestUntil = latestUntil;
        }

        static <T> Parsed<T> hit(T value) {
            return new Parsed<>(true, false, value, 0L, 0L);
        }

        static <T> Parsed<T> logicalHit(T value, long freshUntil, long latestUntil) {
            return new Parsed<>(true, false, value, freshUntil, latestUntil);
        }

        static <T> Parsed<T> empty() {
            return new Parsed<>(false, true, null, 0L, 0L);
        }

        static <T> Parsed<T> miss() {
            return new Parsed<>(false, false, null, 0L, 0L);
        }
    }
}
