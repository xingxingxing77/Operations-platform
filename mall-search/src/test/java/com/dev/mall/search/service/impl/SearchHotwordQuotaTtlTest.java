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
 * 批115（审查修复）：热搜「每来源词数配额」键的 TTL 补偿（T-26 同族）。
 *
 * <p>改前只在 {@code words==1} 时 expire ⇒「incr 成功但 expire 前失败/进程挂掉」会留下**永久无 TTL** 的键，
 * 把该来源的配额窗口永久占死（热搜记数悄悄停摆）。改后照 {@code UmsMemberCacheServiceImpl#incrAuthCodeCounter}
 * 的补偿口径：{@code words==1 || ttl<0} 时设置 TTL；TTL 正常时不重复设置（固定窗口，不是每次续期的滑动窗口）。
 * 零容器：StringRedisTemplate 全 mock。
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