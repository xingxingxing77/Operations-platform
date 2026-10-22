package com.dev.mall.search.service.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 热搜词「每来源词数配额」Redis 键的 TTL 补偿测试。无容器：StringRedisTemplate 全用 mock。
 *
 * <p>修复前只在计数首次为 1 时设置过期时间：如果 increment 成功后、设置 TTL 之前失败或进程退出，
 * 键会永久没有 TTL，该来源的配额窗口被永久占满，热搜计数会悄悄停摆。
 *
 * <p>修复后参照 {@code UmsMemberCacheServiceImpl#incrAuthCodeCounter} 的补偿做法：
 * 计数为 1，或者查询发现键没有 TTL（返回值小于 0）时补设过期时间；
 * TTL 正常时不重复设置，保持固定窗口语义，而不是每次请求都续期的滑动窗口。
 */
class SearchHotwordQuotaTtlTest {

    private static final String QUOTA_KEY = "mall-dev:search:hotword:dedup:quota:1.2.3.4";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

    private SearchHotwordServiceImpl service() {
        when(redis.opsForValue()).thenReturn(valueOps);
        return new SearchHotwordServiceImpl(redis, "mall-dev", 10, 60, 5, "");
    }

    @Test
    @DisplayName("批115 判据①：计数已 >1 但键没有 TTL ⇒ 补设 expire（改前这条不生效）")
    void missingTtlIsCompensated() {
        SearchHotwordServiceImpl s = service();
        when(valueOps.increment(QUOTA_KEY)).thenReturn(2L);
        when(redis.getExpire(QUOTA_KEY)).thenReturn(-1L);

        s.record("小米手机", "1.2.3.4");

        verify(redis).expire(eq(QUOTA_KEY), eq(Duration.ofSeconds(60)));
    }

    @Test
    @DisplayName("批115 判据②：首次计数（==1）照旧设置 TTL（原有行为不许丢）")
    void firstHitStillSetsTtl() {
        SearchHotwordServiceImpl s = service();
        when(valueOps.increment(QUOTA_KEY)).thenReturn(1L);
        when(redis.getExpire(QUOTA_KEY)).thenReturn(-2L);

        s.record("小米手机", "1.2.3.4");

        verify(redis).expire(eq(QUOTA_KEY), eq(Duration.ofSeconds(60)));
    }

    @Test
    @DisplayName("批115 边界：TTL 正常（>0）时不许重复设置——别把固定窗口写成每次续期的滑动窗口")
    void healthyTtlIsNotTouched() {
        SearchHotwordServiceImpl s = service();
        when(valueOps.increment(QUOTA_KEY)).thenReturn(2L);
        when(redis.getExpire(QUOTA_KEY)).thenReturn(42L);

        s.record("小米手机", "1.2.3.4");

        verify(redis, never()).expire(anyString(), any(Duration.class));
    }
}