package com.dev.mall.admin.auth.config;

import com.dev.mall.admin.auth.config.AdminLoginRateLimiter;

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
 * 后台登录限流器（{@link AdminLoginRateLimiter}）针对真 Redis 的集成测试：用 Testcontainers
 * 独立起一个 {@code redis:7} 容器，不使用共享的 cm-redis。
 *
 * <p>这里验证的是单元测试覆盖不到的两件事：一是 Lua 单脚本的并发原子性 —— 30 个并发请求抢同一
 * 账号+IP，放行数必须恰好等于上限，先读后写的实现会超放；二是 Redis 真连不上时的 fail-open
 * 行为 —— 放行登录，且必须快速返回。另验证计数键的 TTL 确实由 Lua 脚本里的 EXPIRE 挂上，
 * 防止计数永不过期造成的静默泄漏。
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

        // 三个维度里 ip+acct 的上限最小（5），因此恰好放行 5 个请求，其余全被挡。
        // 并发下靠后的请求可能让账号维度（上限 10）也越线，而组件按 acct > ip > ip+acct 的顺序
        // 返回先命中的维度，所以只断言归因落在 {acct, ip+acct} 之内，不断言具体是哪一个维度 ——
        // 否则判定顺序一变，测试就会误报。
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
        // 命令超时 250ms + 建连 250ms：一次登录的放行判定必须毫秒级完成。
        // 不设命令超时时 Lettuce 默认会挂 60 秒，这条上限就是防该问题回归。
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
