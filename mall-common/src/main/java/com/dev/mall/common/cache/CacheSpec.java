package com.dev.mall.common.cache;

/**
 * 一类缓存的参数：业务名、基准有效期、空值标记时长、锁时长、等待节奏、同时查库的名额上限。
 *
 * <p>业务名只用于分指标和分回源名额，不进 Redis 键；键里带的是业务名派生前缀，不带 Java 类名。
 */
public record CacheSpec(String bizName, long baseTtlSeconds, long nullTtlSeconds,
                        long lockTtlSeconds, long waitMillis, int waitRounds, int maxConcurrentLoads) {

    /** 默认值：空值标记 60 秒、锁 10 秒、每轮等 50 毫秒共 10 轮（最长 500 毫秒）、同时查库 32 个。 */
    public static CacheSpec of(String bizName, long baseTtlSeconds) {
        return new CacheSpec(bizName, baseTtlSeconds, 60L, 10L, 50L, 10, 32);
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
    }
}
