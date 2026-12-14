package com.dev.mall.common.cache;

/**
 * 一类缓存的参数：业务名、基准有效期、空值标记时长、锁时长、等待节奏、带锁回源的名额上限。
 *
 * <p>业务名进键前缀（{@code mall-dev:cache:<业务名>:<键>}），也用于分指标和分回源名额；键和值都不带 Java 类名。
 * 同一业务名必须始终用同一套参数：名额上限只按第一次出现的规格创建，后面的不会覆盖。
 */
public record CacheSpec(String bizName, long baseTtlSeconds, long nullTtlSeconds,
                        long lockTtlSeconds, long waitMillis, int waitRounds, int maxConcurrentLoads) {

    /**
     * 默认值：空值标记 60 秒、锁 10 秒、每轮等 50 毫秒共 10 轮（9 次等待约 450 毫秒，
     * 加上每轮 Redis 往返实测最坏约 520 毫秒）、带锁回源 32 个。
     */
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
