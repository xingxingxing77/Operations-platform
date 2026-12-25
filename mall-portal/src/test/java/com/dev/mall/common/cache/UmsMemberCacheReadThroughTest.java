package com.dev.mall.common.cache;

import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.member.service.impl.UmsMemberCacheServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 判据：{@link UmsMemberCacheServiceImpl} 迁到共享组件后的读穿与三防（原 6 条 + 新增"只删自己的锁"）。
 *
 * <p>① 库中不存在的 id 只重建一次并写 60 秒空值标记，清缓存后恢复重建；② 正常值读穿返回同一对象、
 * TTL 落在抖动区间、自己的锁用后即释放；③ 多轮 TTL 全在区间且不恒定；④ 锁被他人占用时等待读他人
 * 重建结果、不打库；⑤ 空值标记命中直接短路；⑥ 锁始终不释放时兜底直查库但不写缓存；
 * ⑦ 别人的锁不碰（只删自己的锁）。
 *
 * <p>夹具说明：{@code StringRedisTemplate} 用 Mockito 应答器模拟带过期时间的内存 KV，时钟可拨；
 * 类放在 {@code com.dev.mall.common.cache} 是为了用组件的测试构造函数（包内可见），
 * 服务本身仍通过反射注入依赖。真 Lua 的"只删自己的锁"另由 {@code StrictCacheClientLockIT} 覆盖。
 */
class UmsMemberCacheReadThroughTest {

    private static final String DATA_KEY = "mall-dev:cache:member:7";
    private static final String LOCK_KEY = DATA_KEY + ":lock";
    private static final long BASE_EXPIRE = 86400L;

    private FakeRedis redis;
    private MutableClock clock;
    private UmsMemberCacheServiceImpl service;
    private AtomicInteger dbCalls;
    /** 第 N 次读主键时由"他人"完成重建（互斥用例用）；null 表示无他人重建。 */
    private final AtomicReference<UmsMember> rebuiltByOthers = new AtomicReference<>();
    private AtomicInteger dataGetCount;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        redis = new FakeRedis(clock);
        dbCalls = new AtomicInteger();
        dataGetCount = new AtomicInteger();
        StrictCacheClient client = new StrictCacheClient(redis.template(), new CacheMetrics(null), clock,
                new Random(7)::nextDouble);
        service = new UmsMemberCacheServiceImpl();
        ReflectionTestUtils.setField(service, "cacheClient", client);
        ReflectionTestUtils.setField(service, "REDIS_EXPIRE", BASE_EXPIRE);
    }

    private Function<Long, UmsMember> loaderReturning(UmsMember result) {
        return id -> {
            dbCalls.incrementAndGet();
            return result;
        };
    }

    private UmsMember member(long id) {
        UmsMember m = new UmsMember();
        m.setId(id);
        m.setUsername("member-" + id);
        return m;
    }

    @Test
    @DisplayName("① 穿透防住：库中不存在的 id 重复读穿只打一次库、写 60s 空值标记；清缓存后恢复重建")
    void nullResultIsCachedOnce() {
        assertThat(service.getMemberReadThrough(7L, loaderReturning(null))).isNull();
        assertThat(dbCalls.get()).isEqualTo(1);
        assertThat(redis.dataTtls()).as("空值标记 TTL 应为 60 秒").containsExactly(60L);

        assertThat(service.getMemberReadThrough(7L, loaderReturning(null))).isNull();
        assertThat(dbCalls.get()).as("标记命中不应再查库").isEqualTo(1);

        service.delMember(7L);
        assertThat(redis.get(DATA_KEY)).as("delMember 应清掉空值标记").isNull();
        assertThat(service.getMemberReadThrough(7L, loaderReturning(null))).isNull();
        assertThat(dbCalls.get()).as("标记清除后应重新重建").isEqualTo(2);
    }

    @Test
    @DisplayName("② 阳性对照：库中存在的 id 读穿返回同一对象、TTL 落在抖动区间、自己的锁用后即释放")
    void existingMemberIsCachedWithJitteredTtl() {
        UmsMember inDb = member(7L);
        UmsMember result = service.getMemberReadThrough(7L, loaderReturning(inDb));

        assertThat(result).isSameAs(inDb);
        assertThat(dbCalls.get()).isEqualTo(1);
        assertThat(redis.dataTtls()).hasSize(1);
        long ttl = redis.dataTtls().get(0);
        long jitter = BASE_EXPIRE / 10;
        assertThat(ttl).as("TTL 应落在基准 ±10% 内").isBetween(BASE_EXPIRE - jitter, BASE_EXPIRE + jitter);
        assertThat(redis.get(LOCK_KEY)).as("重建完成后自己的锁应已释放").isNull();
    }

    @Test
    @DisplayName("③ TTL 抖动：多轮重建写入的 TTL 全落在基准 ±10% 内且不恒定")
    void writtenTtlsAreJitteredNotConstant() {
        for (int round = 0; round < 20; round++) {
            redis.delete(DATA_KEY);
            dbCalls.set(0);
            assertThat(service.getMemberReadThrough(7L, loaderReturning(member(7L)))).isNotNull();
        }
        long jitter = BASE_EXPIRE / 10;
        assertThat(redis.dataTtls()).hasSize(20)
                .allSatisfy(ttl -> assertThat(ttl).isBetween(BASE_EXPIRE - jitter, BASE_EXPIRE + jitter));
        assertThat(new HashSet<>(redis.dataTtls())).as("TTL 不应恒定").hasSizeGreaterThan(1);
    }

    @Test
    @DisplayName("④ 互斥：锁被他人占用时等待后读到他人重建的结果，不打库")
    void waitsForOthersRebuildWhenLockIsTaken() {
        String raw = warmRaw();
        redis.clear();
        redis.putRaw(LOCK_KEY, "other-token", 10_000L);
        redis.onMissOnce(DATA_KEY, () -> redis.putRaw(DATA_KEY, raw, 10_000L));

        UmsMember result = service.getMemberReadThrough(7L, loaderReturning(member(7L)));

        assertThat(result.getId()).isEqualTo(7L);
        assertThat(result.getUsername()).isEqualTo("member-7");
        assertThat(dbCalls.get()).as("锁被占时应等待他人重建，不打库").isZero();
    }

    @Test
    @DisplayName("⑤ 空值标记命中直接短路：不打库、不重建")
    void nullMarkShortCircuitsWithoutDb() {
        service.getMemberReadThrough(7L, loaderReturning(null));
        dbCalls.set(0);

        assertThat(service.getMemberReadThrough(7L, loaderReturning(member(7L)))).isNull();
        assertThat(dbCalls.get()).as("标记命中不应打库").isZero();
        assertThat(redis.dataTtls()).hasSize(1);
    }

    @Test
    @DisplayName("⑥ 锁的牙：锁被他人占用且他人始终未重建出来时，等满上限后兜底直查库、但不写缓存")
    void fallsThroughToDbWithoutWritingWhenLockNeverFrees() {
        redis.putRaw(LOCK_KEY, "other-token", 10_000L);
        UmsMember inDb = member(7L);

        UmsMember result = service.getMemberReadThrough(7L, loaderReturning(inDb));

        assertThat(result).isSameAs(inDb);
        assertThat(dbCalls.get()).isEqualTo(1);
        assertThat(redis.get(DATA_KEY)).as("兜底直查库不得写缓存").isNull();
    }

    @Test
    @DisplayName("⑦ 只删自己的锁：别人的锁原样保留（释放走令牌比对，不再 finally 直接删）")
    void doesNotDeleteOthersLock() {
        redis.putRaw(LOCK_KEY, "other-token", 10_000L);

        service.getMemberReadThrough(7L, loaderReturning(member(7L)));

        assertThat(redis.get(LOCK_KEY)).as("别人的锁不得被删").isEqualTo("other-token");
    }

    /** 先正常写一次，取回组件序列化出的原始串，供"他人重建"用例复用。 */
    private String warmRaw() {
        service.getMemberReadThrough(7L, loaderReturning(member(7L)));
        String raw = redis.get(DATA_KEY);
        dbCalls.set(0);
        return raw;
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
            if (key.startsWith("mall-dev:cache:member:") && !key.endsWith(":lock")) {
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
