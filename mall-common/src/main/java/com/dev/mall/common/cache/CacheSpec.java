package com.dev.mall.common.cache;

/**
 * 一类缓存的参数：业务名、基准有效期、空值标记时长、锁时长、等待节奏、带锁回源的名额上限，
 * 以及逻辑过期（R-P6）才会用的「允许返回旧值」标记与最晚物理过期上限。
 *
 * <p>业务名进键前缀（{@code mall-dev:cache:<业务名>:<键>}），也用于分指标和分回源名额；键和值都不带 Java 类名。
 * 同一业务名必须始终用同一套参数：名额上限只按第一次出现的规格创建，后面的不会覆盖。
 *
 * <p>严格缓存用 {@link #of}（{@code allowStale=false}）；只有展示类缓存才允许用 {@link #display}
 * 走逻辑过期读取，身份、权限、库存、订单、支付类缓存一律不返回旧值。
 */
public record CacheSpec(String bizName, long baseTtlSeconds, long nullTtlSeconds,
                        long lockTtlSeconds, long waitMillis, int waitRounds, int maxConcurrentLoads,
                        boolean allowStale, long maxStaleSeconds) {

    /** 逻辑过期的物理过期上限默认 24 小时：超过太久不再返回旧值。 */
    public static final long DEFAULT_MAX_STALE_SECONDS = 86_400L;

    /** 严格缓存的默认规格；与 R-P1 交付时同形（allowStale=false）。 */
    public CacheSpec(String bizName, long baseTtlSeconds, long nullTtlSeconds,
                     long lockTtlSeconds, long waitMillis, int waitRounds, int maxConcurrentLoads) {
        this(bizName, baseTtlSeconds, nullTtlSeconds, lockTtlSeconds, waitMillis, waitRounds,
                maxConcurrentLoads, false, DEFAULT_MAX_STALE_SECONDS);
    }

    /**
     * 默认值：空值标记 60 秒、锁 10 秒、每轮等 50 毫秒共 10 轮（9 次等待约 450 毫秒，
     * 加上每轮 Redis 往返实测最坏约 520 毫秒）、带锁回源 32 个。
     */
    public static CacheSpec of(String bizName, long baseTtlSeconds) {
        return new CacheSpec(bizName, baseTtlSeconds, 60L, 10L, 50L, 10, 32,
                false, DEFAULT_MAX_STALE_SECONDS);
    }

    /** 展示类缓存的逻辑过期规格：新鲜期 = baseTtlSeconds，物理过期上限默认 24 小时。 */
    public static CacheSpec display(String bizName, long freshTtlSeconds) {
        return display(bizName, freshTtlSeconds, DEFAULT_MAX_STALE_SECONDS);
    }

    /** 展示类缓存的逻辑过期规格；测试可传更短的最晚物理过期上限来拨时钟验证。 */
    public static CacheSpec display(String bizName, long freshTtlSeconds, long maxStaleSeconds) {
        return new CacheSpec(bizName, freshTtlSeconds, 60L, 10L, 50L, 10, 32,
                true, maxStaleSeconds);
    }

    public CacheSpec {
        if (bizName == null || bizName.isBlank()) {
            throw new IllegalArgumentException("bizName 不能为空");
        }
        if (baseTtlSeconds <= 0 || nullTtlSeconds <= 0 || lockTtlSeconds <= 0) {
            throw new IllegalArgumentException("有效期与锁时长必须为正数：" + bizName);
        }
        if (waitMillis <= 0 || waitRounds <= 0 || maxConcurrentLoads <= 0) {
            throw new IllegalArgumentException("等待节奏与回源名额必须为正数：" + bizName);
        }
        if (maxStaleSeconds <= 0) {
            throw new IllegalArgumentException("最晚物理过期上限必须为正数：" + bizName);
        }
        if (allowStale && maxStaleSeconds < baseTtlSeconds) {
            throw new IllegalArgumentException("最晚物理过期上限不能早于新鲜截止：" + bizName);
        }
    }
}
