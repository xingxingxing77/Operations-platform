package com.dev.mall.common.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 缓存读取的计数与计时：指标名 {@code cache.load} / {@code cache.load.duration}，
 * 标签只带业务名和结果类别，不带会员编号、用户编号或键名。
 *
 * <p>registry 可以为空（mall-common 对 micrometer-core 是 provided 依赖，下游可能没带），
 * 为空时只计数不埋点，不影响读取本身。
 */
public class CacheMetrics {

    static final String LOAD_METRIC = "cache.load";
    static final String DURATION_METRIC = "cache.load.duration";

    private final MeterRegistry registry;

    public CacheMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** 记一次读取：结果类别（count 维度）与耗时。耗时也按业务名分，便于看哪类缓存拖慢请求。 */
    public void record(String bizName, CacheOutcome.Kind kind, long nanos) {
        if (registry == null) {
            return;
        }
        Counter.builder(LOAD_METRIC)
                .tag("biz", bizName)
                .tag("result", kind.name().toLowerCase(Locale.ROOT))
                .register(registry)
                .increment();
        Timer.builder(DURATION_METRIC)
                .tag("biz", bizName)
                .register(registry)
                .record(nanos, TimeUnit.NANOSECONDS);
    }
}
