package com.dev.mall.common.cache;

/**
 * 一次读取的结果：值 + 它是怎么来的（命中、空值标记、自己重建、等到别人的结果、兜底查库）。
 *
 * <p>值本身仍由 {@link StrictCacheClient#getOrLoad} 直接返回；需要分辨来路的调用方（指标、测试、
 * 需要打告警的分支）用 {@link StrictCacheClient#read}。
 */
public record CacheOutcome<T>(T value, Kind kind) {

    public enum Kind {
        /** 缓存里有数据，直接返回，没有查库。 */
        HIT,
        /** 缓存里是空值标记，返回空，没有查库。 */
        EMPTY,
        /** 自己拿到锁并完成查库与写回。 */
        REBUILT,
        /** 锁被别人占着，等待期间读到了别人重建的结果。 */
        WAITED,
        /** 抢不到锁或回源名额满，等满上限后直接查库（这次不写缓存）。 */
        FALLBACK,
        /** 逻辑过期读到旧值：立刻返回旧值，同时已安排一次后台刷新（R-P6 展示类专用）。 */
        STALE
    }

    public static <T> CacheOutcome<T> hit(T value) {
        return new CacheOutcome<>(value, Kind.HIT);
    }

    public static <T> CacheOutcome<T> empty() {
        return new CacheOutcome<>(null, Kind.EMPTY);
    }
}
