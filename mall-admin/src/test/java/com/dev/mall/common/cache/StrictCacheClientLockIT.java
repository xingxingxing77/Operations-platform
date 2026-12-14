package com.dev.mall.common.cache;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 判据⑦：释放锁只删自己那把（对应开工清单 R-P1 的 ⑦）。
 *
 * <p>为什么不在单元测试里测：释放走的是 Redis Lua 脚本，内存假 Redis 执行不了 Lua，
 * 「先比对令牌再删」的原子语义只有真 Redis 能验。这里用 Testcontainers 独立起 {@code redis:7}，
 * 不碰共享的原生 Redis，也不依赖服务上下文。
 */
@Tag("integration")
class StrictCacheClientLockIT {

    private static final String LOCK_KEY = "mall-dev:cache:lock-it:42:lock";

    private static GenericContainer<?> REDIS;
    private static LettuceConnectionFactory factory;

    /**
     * 默认用 Testcontainers 起一次性 {@code redis:7}；本机 Docker 引擎不可用时，
     * 可用 {@code -Dcache.it.redis.port=<临时实例端口>} 指向一个本地临时 Redis（只做演练，不指共享实例）。
     */
    @BeforeAll
    static void startRedis() {
        String externalPort = System.getProperty("cache.it.redis.port");
        String host;
        int port;
        if (externalPort != null) {
            host = "127.0.0.1";
            port = Integer.parseInt(externalPort);
        } else {
            REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);
            REDIS.start();
            host = REDIS.getHost();
            port = REDIS.getMappedPort(6379);
        }
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(host, port);
        factory = new LettuceConnectionFactory(cfg);
        factory.afterPropertiesSet();
    }

    @AfterAll
    static void stopRedis() {
        if (factory != null) {
            factory.destroy();
        }
        if (REDIS != null) {
            REDIS.stop();
        }
    }

    private static StringRedisTemplate template() {
        StringRedisTemplate template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        return template;
    }

    private static StrictCacheClient client(StringRedisTemplate template) {
        return new StrictCacheClient(template, new CacheMetrics(null), Clock.systemUTC(), () -> 0.5);
    }

    @Test
    @DisplayName("⑦ 别人的锁不动：令牌不匹配时脚本返回 0，键原样保留")
    void releasesOnlyOwnLock() {
        StringRedisTemplate template = template();
        StrictCacheClient client = client(template);
        try {
            template.delete(LOCK_KEY);
            template.opsForValue().set(LOCK_KEY, "other-token");

            client.releaseLock(LOCK_KEY, "my-token");
            assertEquals("other-token", template.opsForValue().get(LOCK_KEY),
                    "令牌不匹配时不得删除别人的锁");

            client.releaseLock(LOCK_KEY, "other-token");
            assertNull(template.opsForValue().get(LOCK_KEY), "自己的锁应被删除");
        } finally {
            template.delete(LOCK_KEY);
        }
    }
}
