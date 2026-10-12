package com.dev.mall.component;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批326 · RL3 第二层「乙」的**真 Redis**判据（Testcontainers `redis:7`，⛔ 不碰共享 cm-redis）。
 *
 * <p>钉的两件是单测**测不到**的：③ Lua 单脚本的**并发原子性**（30 发并发抢同一账号+同一 IP，
 * 恰好放行上限条 —— 先读后写的实现会超放）；④ **fail-open 的真形状**（真连不上 ⇒ 放行）。
 * 外加一条现证：键的 TTL 真被 Lua 的 EXPIRE 挂上（防"计数永不过期"的静默泄漏）。
 */
@Tag("integration")
class AdminLoginRateLimiterIT {

    private static GenericContainer<?> REDIS;

    @BeforeAll
    static void startRedis() {
        REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);
        REDIS.start();
    }

    @AfterAll
    static void stopRedis() {
        if (REDIS != null) {
            REDIS.stop();
        }
    }

    private static AdminLoginRateLimiter limiter() {
        return new AdminLoginRateLimiter(REDIS.getHost(), REDIS.getMappedPort(6379), "",
                AdminLoginRateLimiter.DEFAULT_TIMEOUT_MS, 60, 10, 40, 5);
    }

    private static StringRedisTemplate probeTemplate() {
        RedisStandaloneConfiguration cfg =
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379));
        cfg.setDatabase(AdminLoginRateLimiter.DB);
        LettuceConnectionFactory f = new LettuceConnectionFactory(cfg);
        f.afterPropertiesSet();
        StringRedisTemplate t = new StringRedisTemplate(f);
        t.afterPropertiesSet();
        return t;
    }

    @Test
    @DisplayName("批326 判据③：30 发并发抢同一 账号+IP ⇒ 恰好放行上限条（Lua 单脚本原子；先读后写会超放）")
    void concurrentBurstAdmitsExactlyTheCap() throws Exception {
        AdminLoginRateLimiter limiter = limiter();
        int n = 30;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger allowed = new AtomicInteger();
        List<String> verdicts = java.util.Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(n);
        for (int i = 0; i < n; i++) {
            pool.execute(() -> {
                try {
                    start.await();
                    String v = limiter.blockedReason("atomic-user", "10.9.9.9");
                    if (v == null) {
                        allowed.incrementAndGet();
                    } else {
                        verdicts.add(v);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "并发没跑完");
        pool.shutdownNow();

        // 三维里 ip+acct 上限最小（5）⇒ 恰好 5 发放行，其余全被挡。
        // 🔴 归因**允许多维都越线**：并发下靠后的那几发 acct 维也过 10 ⇒ 判定顺序（acct > ip > ip+acct）
        //    会先报 acct —— 断言收「被挡且归因 ∈ {acct, ip+acct}」，⛔ 不断言单一维（那是把我的
        //    判定顺序抄进断言里，改顺序就假红）。
        assertEquals(5, allowed.get(), "放行数必须**恰好**等于最小维上限（多一发=竞态、少一发=过度拦截）");
        assertEquals(n - 5, verdicts.size());
        assertTrue(verdicts.stream().allMatch(v -> "ip+acct".equals(v) || "acct".equals(v)),
                "被挡的归因只许落在已越线的维度上：" + verdicts);
        assertTrue(verdicts.stream().noneMatch("ip"::equals), "ip 维（cap 40）在 30 发里不该越线：" + verdicts);
    }

    @Test
    @DisplayName("批326 判据④：Redis 真连不上 ⇒ fail-open（放行）—— 且必须是**快** fail-open（批326 活体现证过 60s 挂死）")
    void unreachableRedisFailsOpen() {
        AdminLoginRateLimiter dead = new AdminLoginRateLimiter("127.0.0.1", 6399, "", AdminLoginRateLimiter.DEFAULT_TIMEOUT_MS, 60, 10, 40, 5);
        long t0 = System.nanoTime();
        assertNull(dead.blockedReason("admin", "127.0.0.2"));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        // 🔴 命令超时 250ms + 建连 250ms：一次登录闸放行判定不许慢过眨眼（活体现证的 60 s 挂死回归防线）
        assertTrue(ms < 3000, "fail-open 必须快（实测 " + ms + "ms；不设命令超时会挂到 Lettuce 默认 60 s）");
    }

    @Test
    @DisplayName("批326 现证：Lua 的 EXPIRE 真把 TTL 挂上了（防计数永不过期的静默泄漏）")
    void ttlIsArmedByTheScript() {
        StringRedisTemplate probe = probeTemplate();
        String key = AdminLoginRateLimiter.PREFIX + "acct:ttl-user";
        probe.delete(key);

        assertNull(limiter().blockedReason("ttl-user", "10.9.9.8"));

        Long ttl = probe.getExpire(key);
        assertTrue(ttl != null && ttl > 0 && ttl <= 60, "acct 键 TTL 应在 (0,60]：" + ttl);
        probe.delete(key);
    }
}
