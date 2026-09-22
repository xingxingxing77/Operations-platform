package com.dev.mall.portal;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.portal.service.UmsMemberCacheService;
import com.dev.mall.portal.service.impl.UmsMemberServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 找回密码侧发码接口的防刷判据（队列 Q10：「流程不做，先堵刷口」）。
 *
 * <p>🔴 建队时（09-20）写的「{@code setAuthCode} 无频次限制」早已被实现推翻 —— 限频、当日上限、
 * 失败次数作废、验证码一次性消费都在 {@code UmsMemberServiceImpl} 里，缺的是**测试与读数**，不是功能。
 * 本类把四档全部钉住（含用反射直接测私有 {@code verifyAuthCode}，它只依赖缓存服务，不需要 DB），
 * 剩下的「真 Redis 里键确实存在且带 TTL」留给运行态判据。
 *
 * <p>桩用调用序列断言（而不只是抛异常），是为了抓住"先发了码再拒绝"这种实现 ——
 * 只断言异常的话，那种错法也会通过。
 */
class AuthCodeRateLimitTest {

    private static final String PHONE = "19900003333";
    private static final String INTERVAL = "sendInterval";
    private static final String DAILY = "sendDaily";
    private static final String FAIL = "verifyFail";

    /** 只实现发码/验码路径用到的方法；其余直接抛，防止用例悄悄漂到 DB 分支 */
    private static final class StubCache implements UmsMemberCacheService {
        private final List<String> calls = new ArrayList<>();
        private long intervalReturn = 1L;
        private long dailyReturn = 1L;
        private long failReturn = 1L;
        private String storedCode;

        @Override
        public void delMember(Long memberId) {
            throw new UnsupportedOperationException("本类不测会员缓存");
        }

        @Override
        public com.dev.mall.model.UmsMember getMember(Long memberId) {
            throw new UnsupportedOperationException("本类不测会员缓存");
        }

        @Override
        public void setMember(com.dev.mall.model.UmsMember member) {
            throw new UnsupportedOperationException("本类不测会员缓存");
        }

        @Override
        public void setAuthCode(String telephone, String authCode) {
            calls.add("setAuthCode");
            storedCode = authCode;
        }

        @Override
        public String getAuthCode(String telephone) {
            return storedCode;
        }

        @Override
        public void delAuthCode(String telephone) {
            calls.add("delAuthCode");
            storedCode = null;
        }

        @Override
        public long incrAuthCodeCounter(String telephone, String counterName, long windowSeconds) {
            calls.add("incr:" + counterName + ":" + windowSeconds);
            if (INTERVAL.equals(counterName)) {
                return intervalReturn;
            }
            if (DAILY.equals(counterName)) {
                return dailyReturn;
            }
            return failReturn;
        }

        @Override
        public void delAuthCodeCounter(String telephone, String counterName) {
            calls.add("delCounter:" + counterName);
        }

        boolean issued() {
            return calls.contains("setAuthCode");
        }

        long windowOf(String counterName) {
            for (String c : calls) {
                if (c.startsWith("incr:" + counterName + ":")) {
                    return Long.parseLong(c.split(":")[2]);
                }
            }
            throw new AssertionError("没有走到 " + counterName + " 计数器，calls=" + calls);
        }
    }

    private static UmsMemberServiceImpl service(StubCache cache, int dailyLimit, int maxFail) {
        UmsMemberServiceImpl svc = new UmsMemberServiceImpl();
        ReflectionTestUtils.setField(svc, "memberCacheService", cache);
        ReflectionTestUtils.setField(svc, "authCodeSendIntervalSeconds", 60L);
        ReflectionTestUtils.setField(svc, "authCodeDailyLimit", dailyLimit);
        ReflectionTestUtils.setField(svc, "authCodeMaxVerifyFail", maxFail);
        ReflectionTestUtils.setField(svc, "AUTH_CODE_EXPIRE_SECONDS", 90L); // 字段就是全大写（源码 :51-52）
        return svc;
    }

    private static boolean verify(UmsMemberServiceImpl svc, String code) {
        return Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(svc, "verifyAuthCode", code, PHONE));
    }

    @Test
    void firstRequestWithinWindowIssuesCode() {
        // 阳性对照：窗口内第一次必须真发码，否则后面所有"被拒"断言都没有意义
        StubCache cache = new StubCache();
        String code = service(cache, 10, 5).generateAuthCode(PHONE);
        assertNotNull(code);
        assertEquals(6, code.length(), "6 位数字码：" + code);
        assertTrue(cache.issued(), cache.calls.toString());
        assertEquals(60L, cache.windowOf(INTERVAL), "间隔窗口取配置值，不能写死在代码里");
        assertEquals(86400L, cache.windowOf(DAILY), "当日窗口应当是一天");
    }

    @Test
    void secondRequestWithinIntervalIsRejectedWithoutIssuing() {
        StubCache cache = new StubCache();
        cache.intervalReturn = 2L;
        ApiException e = assertThrows(ApiException.class, () -> service(cache, 10, 5).generateAuthCode(PHONE));
        assertTrue(e.getMessage().contains("频繁"), e.getMessage());
        assertFalse(cache.issued(), "被间隔挡下时不得再发码：" + cache.calls);
    }

    @Test
    void dailyLimitRejectsTheRequestRightAfterTheThreshold() {
        StubCache cache = new StubCache();
        cache.dailyReturn = 11L;   // 上限 10
        ApiException e = assertThrows(ApiException.class, () -> service(cache, 10, 5).generateAuthCode(PHONE));
        assertTrue(e.getMessage().contains("上限"), e.getMessage());
        assertFalse(cache.issued(), "超限那次不得真的发出第 11 枚码：" + cache.calls);
    }

    @Test
    void rightCodeIsConsumedOnceAndFailCounterIsCleared() {
        // 一次性消费：成功后删码 + 清失败计数，同一个码第二次用必须失败
        StubCache cache = new StubCache();
        cache.storedCode = "123456";
        UmsMemberServiceImpl svc = service(cache, 10, 5);

        assertTrue(verify(svc, "123456"));
        assertTrue(cache.calls.contains("delAuthCode"), cache.calls.toString());
        assertTrue(cache.calls.contains("delCounter:" + FAIL), cache.calls.toString());
        assertNull(cache.storedCode, "码必须已作废");
        assertFalse(verify(svc, "123456"), "同一个码不能再用第二次");
    }

    @Test
    void reachingFailCapInvalidatesTheCode() {
        // 6 位码只有 1e6 种组合：失败到达上限不作废码，就等于给穷举留了窗口
        StubCache cache = new StubCache();
        cache.storedCode = "123456";
        cache.failReturn = 5L;      // == authCodeMaxVerifyFail
        UmsMemberServiceImpl svc = service(cache, 10, 5);

        assertFalse(verify(svc, "000000"));
        assertTrue(cache.calls.contains("delAuthCode"), "达上限必须作废验证码：" + cache.calls);
        assertNull(cache.storedCode);
        assertEquals(90L, cache.windowOf(FAIL), "失败计数要与码同寿命（用 authCodeExpireSeconds）");
    }
}
