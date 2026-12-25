package com.dev.mall.admin.auth.config;

import com.dev.mall.admin.auth.config.AdminLoginRateLimiter;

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
 * {@link AdminLoginRateLimiter}（后台登录接口的第二层限流）的单元测试。
 *
 * <p>全离线：用 Mockito 替身 {@link StringRedisTemplate}，不建立真实 Redis 连接。
 * 覆盖四件事：一是三个维度（账号 / IP / IP+账号）上限的边界——计数等于上限时放行、超过上限才拦截，
 * 以及拦截原因归属到哪个维度；二是 Redis 不可达或脚本返回形状不对时必须放行（fail-open），
 * 登录入口不能被限流组件自身的故障拖死；三是 Redis 计数键的形状（前缀 + 账号归一 + 三个维度的拼法）；
 * 四是某维上限非正时只关闭该维的判定，其余维度照常生效。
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
        // 计数 == cap 时放行（第 cap 次仍允许）、cap+1 才挡 —— 边界上下各测一次，off-by-one 的错误藏不住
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
