package com.dev.mall.component;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批326 · RL3 第二层「乙」判据（全离线，`StringRedisTemplate` 替身，⛔ 不发网络）。
 *
 * <p>钉的四件：① 三维上限的**边界**（== cap 放行、cap+1 挡）与维度归因；② **fail-open**
 * （Redis 抛 / 返回形状不对 ⇒ 放行，登录口不许被缓存面拖死，D101 声明）；③ 键形（前缀 + 账号归一 +
 * 三个维度拼法）；④ cap≤0 = 关该维（只停判定）。
 */
class AdminLoginRateLimiterTest {

    private static StringRedisTemplate redisReturning(Long... counts) {
        StringRedisTemplate t = Mockito.mock(StringRedisTemplate.class);
        Mockito.when(t.execute(Mockito.any(), Mockito.anyList(), Mockito.any()))
                .thenReturn(List.of(counts));
        return t;
    }

    private static AdminLoginRateLimiter limiter(StringRedisTemplate t) {
        return new AdminLoginRateLimiter(t, 60, 10, 40, 5);
    }

    @Test
    void underAllCaps_passes() {
        assertNull(limiter(redisReturning(1L, 2L, 3L)).blockedReason("admin", "127.0.0.2"));
    }

    @Test
    void boundary_isStrictlyGreaterThanCap() {
        // == cap 放行（第 cap 发仍允许）、cap+1 挡 —— 上下各一发，off-by-one 变异起不了身
        assertNull(limiter(redisReturning(10L, 1L, 1L)).blockedReason("admin", "127.0.0.2"));
        assertEquals("acct", limiter(redisReturning(11L, 1L, 1L)).blockedReason("admin", "127.0.0.2"));
        assertNull(limiter(redisReturning(1L, 40L, 1L)).blockedReason("admin", "127.0.0.2"));
        assertEquals("ip", limiter(redisReturning(1L, 41L, 1L)).blockedReason("admin", "127.0.0.2"));
        assertNull(limiter(redisReturning(1L, 1L, 5L)).blockedReason("admin", "127.0.0.2"));
        assertEquals("ip+acct", limiter(redisReturning(1L, 1L, 6L)).blockedReason("admin", "127.0.0.2"));
    }

    @Test
    void redisDown_failsOpen() {
        StringRedisTemplate broken = Mockito.mock(StringRedisTemplate.class);
        Mockito.when(broken.execute(Mockito.any(), Mockito.anyList(), Mockito.any()))
                .thenThrow(new RedisConnectionFailureException("connection refused"));
        assertNull(limiter(broken).blockedReason("admin", "127.0.0.2"),
                "🔴 D101：Redis 不可达 ⇒ fail-open（退化成第一层），⛔ 不许把登录口拖死");
    }

    @Test
    void unexpectedScriptShape_failsOpen() {
        StringRedisTemplate weird = Mockito.mock(StringRedisTemplate.class);
        Mockito.when(weird.execute(Mockito.any(), Mockito.anyList(), Mockito.any())).thenReturn(null);
        assertNull(limiter(weird).blockedReason("admin", "127.0.0.2"));
        assertNull(limiter(redisReturning(1L, 1L)).blockedReason("admin", "127.0.0.2"));
    }

    @Test
    void zeroOrNegativeCap_disablesThatDimensionOnly() {
        AdminLoginRateLimiter noAcct = new AdminLoginRateLimiter(redisReturning(999L, 1L, 1L), 60, 0, 40, 5);
        assertNull(noAcct.blockedReason("admin", "127.0.0.2"), "acct 维关掉 ⇒ 即使 999 也不挡");
        AdminLoginRateLimiter ipStrip = new AdminLoginRateLimiter(redisReturning(1L, 999L, 6L), 60, 10, -1, 5);
        assertEquals("ip+acct", ipStrip.blockedReason("admin", "127.0.0.2"),
                "ip 维关掉后 ip+acct 维仍要在岗（判定按维独立）");
    }

    @Test
    void keysCarryPrefixThreeDimensionsAndNormalizedAccount() {
        StringRedisTemplate t = redisReturning(1L, 1L, 1L);
        limiter(t).blockedReason("  ADMIN_x  ", "127.0.0.2");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        Mockito.verify(t).execute(Mockito.any(), keys.capture(), Mockito.any());
        List<String> sent = keys.getValue();
        assertEquals(3, sent.size());
        assertTrue(sent.get(0).equals("mall:admin:rl:login:acct:admin_x"), sent.get(0));
        assertTrue(sent.get(1).equals("mall:admin:rl:login:ip:127.0.0.2"), sent.get(1));
        assertTrue(sent.get(2).equals("mall:admin:rl:login:ipacct:127.0.0.2:admin_x"), sent.get(2));
    }

    @Test
    void accountIsTruncatedTo64() {
        String longAcct = "a".repeat(100);
        assertEquals(64, AdminLoginRateLimiter.normalize(longAcct).length());
        assertEquals("", AdminLoginRateLimiter.normalize(null));
    }
}
