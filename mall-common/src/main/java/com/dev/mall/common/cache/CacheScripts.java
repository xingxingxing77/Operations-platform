package com.dev.mall.common.cache;

import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * 组件用到的 Redis 脚本。脚本在 Redis 里一口气执行完，中间不会被别的命令插队。
 *
 * <p>释放锁必须比对令牌：只认自己加的锁；直接 {@code DEL} 会把别人刚续上的锁删掉，
 * 让两拨请求同时进库（互斥形同虚设）。版本比较写回与带版本号的失效给逻辑过期（R-P6）用。
 */
public final class CacheScripts {

    /** 只释放自己的锁；令牌对不上返回 0，键原样保留。 */
    private static final String RELEASE_LOCK_LUA =
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end";

    /**
     * 带版本比较的写回：刷新开始时的版本与守卫键当前值不一致就放弃（期间业务更新过），
     * 避免旧快照盖掉新值。KEYS[1]=数据键 KEYS[2]=版本守卫键；ARGV[1]=开始版本 ARGV[2]=新值 ARGV[3]=物理过期毫秒。
     */
    private static final String VERSIONED_WRITE_LUA =
            "local guard = redis.call('GET', KEYS[2])\n"
                    + "local cur = guard and tonumber(guard) or 0\n"
                    + "if cur ~= tonumber(ARGV[1]) then return 0 end\n"
                    + "redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])\n"
                    + "redis.call('DEL', KEYS[2])\n"
                    + "return 1";

    /**
     * 逻辑过期的主动失效：删数据键与把版本守卫加一放在同一条脚本里，保证原子。
     * 取守卫当前值与信封版本号的较大者再加一（之前失败过的刷新写回造成过版本空洞时也不倒退）。
     * KEYS[1]=数据键 KEYS[2]=版本守卫键；ARGV[1]=守卫键存活毫秒。
     */
    private static final String INVALIDATE_WITH_VERSION_LUA =
            "local cur = tonumber(redis.call('GET', KEYS[2]) or '0') or 0\n"
                    + "local env = redis.call('GET', KEYS[1])\n"
                    + "if env then\n"
                    + "  local ev = tonumber(string.match(env, '^{\"v\":(%d+)'))\n"
                    + "  if ev and ev > cur then cur = ev end\n"
                    + "end\n"
                    + "redis.call('DEL', KEYS[1])\n"
                    + "redis.call('SET', KEYS[2], cur + 1, 'PX', ARGV[1])\n"
                    + "return cur + 1";

    private static final RedisScript<Long> RELEASE_LOCK =
            new DefaultRedisScript<>(RELEASE_LOCK_LUA, Long.class);
    private static final RedisScript<Long> VERSIONED_WRITE =
            new DefaultRedisScript<>(VERSIONED_WRITE_LUA, Long.class);
    private static final RedisScript<Long> INVALIDATE_WITH_VERSION =
            new DefaultRedisScript<>(INVALIDATE_WITH_VERSION_LUA, Long.class);

    private CacheScripts() {
    }

    public static RedisScript<Long> releaseLock() {
        return RELEASE_LOCK;
    }

    public static RedisScript<Long> versionedWrite() {
        return VERSIONED_WRITE;
    }

    public static RedisScript<Long> invalidateWithVersion() {
        return INVALIDATE_WITH_VERSION;
    }
}
