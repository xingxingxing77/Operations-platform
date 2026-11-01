package com.dev.mall.service.impl;

import com.dev.mall.common.service.RedisService;
import com.dev.mall.model.UmsAdmin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 判据：{@link UmsAdminCacheServiceImpl#getAdminReadThrough} 的缓存三防。
 *
 * <p>编号列出验证什么：① 空值标记防穿透——库中不存在的 id 只重建一次，后续读不再打库，
 * 标记被 {@code delAdmin} 清掉后恢复正常重建；② 正常值读穿的阳性对照——命中返回同一对象、写入带抖动 TTL；
 * ③ TTL 抖动——多次写入的 TTL 全落在基准 ±10% 内且不恒定；④ 重建互斥——锁被他人占用时等待读他人重建的结果，不打库；
 * ⑤ 空值标记命中直接短路，不打库；⑥ 锁的牙——锁被占且他人没重建出来时兜底直查库但不得写缓存。
 *
 * <p>夹具说明：{@code RedisService} 用 Mockito 应答器模拟一块内存 KV（值与 TTL 全记录，锁的占用由用例预置），
 * 模拟库的 {@code dbLoader} 用计数 lambda 充当——打了几次库是这些用例的核心断言，纯逻辑判据不依赖真实 Redis。
 */
class UmsAdminCacheReadThroughTest {

    private static final String ADMIN_KEY = "mall-dev:ums:admin:7";
    private static final String LOCK_KEY = ADMIN_KEY + ":rebuildLock";
    private static final long BASE_EXPIRE = 86400L;

    /** 模拟 Redis 的内存 KV：键 → 值。 */
    private Map<String, Object> store;
    /** 模拟 Redis 的内存 KV：键 → 写入时的 TTL 参数。 */
    private Map<String, Long> ttlOfKey;
    /** 主键写入的 TTL 参数留痕（抖动用例采集用）。 */
    private List<Long> adminSetTtls;
    /** 第 N 次读主键时由"他人"完成重建（互斥用例用）；null 表示无他人重建。 */
    private final AtomicReference<UmsAdmin> rebuiltByOthers = new AtomicReference<>();
    /** 主键被读的次数：供"他人重建"用例区分入口读（必 miss）与等待后的读（命中他人写入）。 */
    private AtomicInteger adminGetCount;
    private UmsAdminCacheServiceImpl service;
    private AtomicInteger dbCalls;

    @BeforeEach
    void setUp() {
        store = new HashMap<>();
        ttlOfKey = new HashMap<>();
        adminSetTtls = new ArrayList<>();
        dbCalls = new AtomicInteger();
        adminGetCount = new AtomicInteger();

        RedisService redisService = Mockito.mock(RedisService.class, invocation -> {
            String method = invocation.getMethod().getName();
            Object[] args = invocation.getArguments();
            switch (method) {
                case "get":
                    Object v = store.get((String) args[0]);
                    if (v == null && ADMIN_KEY.equals(args[0])) {
                        int nth = adminGetCount.incrementAndGet();
                        UmsAdmin others = rebuiltByOthers.get();
                        // 第 1 次读必 miss；此后若预置了"他人重建"，视为等待期结束、读到他人写入的值
                        if (nth > 1 && others != null) {
                            v = others;
                            store.put(ADMIN_KEY, v);
                        }
                    }
                    return v;
                case "set":
                    store.put((String) args[0], args[1]);
                    ttlOfKey.put((String) args[0], (Long) args[2]);
                    if (ADMIN_KEY.equals(args[0])) {
                        adminSetTtls.add((Long) args[2]);
                    }
                    return null;
                case "del":
                    return store.remove((String) args[0]) != null;
                case "setIfAbsent":
                    String key = (String) args[0];
                    if (store.containsKey(key)) {
                        return Boolean.FALSE;
                    }
                    store.put(key, args[1]);
                    ttlOfKey.put(key, (Long) args[2]);
                    return Boolean.TRUE;
                default:
                    return Mockito.RETURNS_DEFAULTS.answer(invocation);
            }
        });

        service = new UmsAdminCacheServiceImpl();
        ReflectionTestUtils.setField(service, "redisService", redisService);
        ReflectionTestUtils.setField(service, "REDIS_DATABASE", "mall-dev");
        ReflectionTestUtils.setField(service, "REDIS_KEY_ADMIN", "ums:admin");
        ReflectionTestUtils.setField(service, "REDIS_EXPIRE", BASE_EXPIRE);
    }

    /** 模拟库：返回 {@code result}，并按调用次数计数。 */
    private Function<Long, UmsAdmin> loaderReturning(UmsAdmin result) {
        return id -> {
            dbCalls.incrementAndGet();
            return result;
        };
    }

    private UmsAdmin admin(long id) {
        UmsAdmin admin = new UmsAdmin();
        admin.setId(id);
        admin.setUsername("admin-" + id);
        return admin;
    }

    @Test
    @DisplayName("① 穿透防住：库中不存在的 id 重复读穿只打一次库、写 60s 空值标记；标记被 delAdmin 清掉后恢复重建")
    void nullResultIsCachedOnce() {
        UmsAdmin loaded = service.getAdminReadThrough(7L, loaderReturning(null));
        assertThat(loaded).isNull();
        assertThat(dbCalls.get()).as("第一次读穿应打一次库").isEqualTo(1);
        assertThat(store.get(ADMIN_KEY)).as("应写入空值标记").isEqualTo("__NULL__");
        assertThat(ttlOfKey.get(ADMIN_KEY)).as("空值标记 TTL 应为 60s").isEqualTo(60L);

        // 同一 id 重放：标记命中，不再打库
        assertThat(service.getAdminReadThrough(7L, loaderReturning(null))).isNull();
        assertThat(dbCalls.get()).as("重放不应再次打库").isEqualTo(1);

        // 标记被写侧清掉（例如该 id 真被新建）：恢复重建
        service.delAdmin(7L);
        assertThat(store).as("delAdmin 应连带清掉空值标记").doesNotContainKey(ADMIN_KEY);
        assertThat(service.getAdminReadThrough(7L, loaderReturning(null))).isNull();
        assertThat(dbCalls.get()).as("标记清除后应重新重建").isEqualTo(2);
    }

    @Test
    @DisplayName("② 阳性对照：库中存在的 id 读穿返回同一对象、TTL 落在抖动区间、锁用后即释放")
    void existingAdminIsCachedWithJitteredTtl() {
        UmsAdmin inDb = admin(7L);
        UmsAdmin result = service.getAdminReadThrough(7L, loaderReturning(inDb));

        assertThat(result).as("应返回库中同一对象").isSameAs(inDb);
        assertThat(dbCalls.get()).isEqualTo(1);
        assertThat(store.get(ADMIN_KEY)).isSameAs(inDb);
        assertThat(ttlOfKey.get(ADMIN_KEY)).as("TTL 应落在基准 ±10% 内")
                .isBetween(BASE_EXPIRE - BASE_EXPIRE / 10, BASE_EXPIRE + BASE_EXPIRE / 10);
        assertThat(store).as("重建完成后锁应已释放").doesNotContainKey(LOCK_KEY);
    }

    @Test
    @DisplayName("③ TTL 抖动：多轮重建写入的 TTL 全落在基准 ±10% 内且不恒定")
    void writtenTtlsAreJitteredNotConstant() {
        for (int round = 0; round < 20; round++) {
            store.remove(ADMIN_KEY);
            dbCalls.set(0);
            UmsAdmin inDb = admin(7L);
            assertThat(service.getAdminReadThrough(7L, loaderReturning(inDb))).isSameAs(inDb);
        }
        assertThat(adminSetTtls).hasSize(20);
        long jitter = BASE_EXPIRE / 10;
        assertThat(adminSetTtls).as("每轮 TTL 都应在 [基准-10%, 基准+10%) 内")
                .allSatisfy(ttl -> assertThat(ttl).isBetween(BASE_EXPIRE - jitter, BASE_EXPIRE + jitter));
        assertThat(new HashSet<>(adminSetTtls)).as("TTL 不应恒等于基准值（抖动被摘掉时此断言红）")
                .hasSizeGreaterThan(1);
    }

    @Test
    @DisplayName("④ 互斥：锁被他人占用时等待后读到他人重建的结果，不打库")
    void waitsForOthersRebuildWhenLockIsTaken() {
        store.put(LOCK_KEY, 1); // 预置：他人持锁
        UmsAdmin others = admin(7L);
        rebuiltByOthers.set(others);

        UmsAdmin result = service.getAdminReadThrough(7L, loaderReturning(admin(7L)));

        assertThat(result).as("应读到他人重建的值").isSameAs(others);
        assertThat(dbCalls.get()).as("锁被占时应等待他人重建，不打库").isZero();
    }

    @Test
    @DisplayName("⑤ 空值标记命中直接短路：不打库、不重建")
    void nullMarkShortCircuitsWithoutDb() {
        store.put(ADMIN_KEY, "__NULL__");

        assertThat(service.getAdminReadThrough(7L, loaderReturning(admin(7L)))).isNull();
        assertThat(dbCalls.get()).as("标记命中不应打库").isZero();
        assertThat(adminSetTtls).as("标记命中不应重写缓存").isEmpty();
    }

    @Test
    @DisplayName("⑥ 锁的牙：锁被他人占用且他人始终未重建出来时，两轮等待后兜底直查库、但不写缓存（不与持锁者竞争写值）")
    void fallsThroughToDbWithoutWritingWhenLockNeverFrees() {
        store.put(LOCK_KEY, 1); // 预置：锁被他人占住且永不释放（他人也没重建出结果）
        UmsAdmin inDb = admin(7L);

        UmsAdmin result = service.getAdminReadThrough(7L, loaderReturning(inDb));

        assertThat(result).as("兜底应返回库中同一对象").isSameAs(inDb);
        assertThat(dbCalls.get()).as("两轮等待仍 miss 后应兜底打库一次").isEqualTo(1);
        assertThat(store).as("兜底直查库不得写缓存（摘掉锁检查时此断言红：会直接重建并写值）")
                .doesNotContainKey(ADMIN_KEY);
        assertThat(adminSetTtls).as("兜底路径不得写缓存").isEmpty();
    }
}
