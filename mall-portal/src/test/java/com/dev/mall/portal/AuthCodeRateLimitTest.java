package com.dev.mall.portal;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.portal.constant.AuthCodeScene;
import com.dev.mall.portal.service.UmsMemberCacheService;
import com.dev.mall.portal.service.impl.UmsMemberServiceImpl;
import com.dev.mall.portal.service.sms.SmsChannel;
import com.dev.mall.portal.util.AuthCodeDigest;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 发码接口的防刷与场景口径（零 Redis 的门禁级测试；真 Redis 那半在 {@code AuthCodeSceneIT}）。
 *
 * <p>🔴 建队时（09-20）写的「{@code setAuthCode} 无频次限制」早已被实现推翻 —— 限频、当日上限、
 * 失败次数作废、验证码一次性消费都在 {@code UmsMemberServiceImpl} 里，缺的是**测试与读数**。
 * 批29 第二步起，键与计数都带 scene、存储换成摘要 ⇒ 本类同时钉住这两件事的**调用序列**。
 *
 * <p>桩用调用序列断言（而不只是抛异常），是为了抓住"先发了码再拒绝"这种实现 ——
 * 只断言异常的话，那种错法也会通过。⚠️ 但「跨场景不通用」不能只在这里断言（桩的键形状是我自己写的，
 * 断言会恒真），那条判据必须落在真 Redis 的 {@code AuthCodeSceneIT}。
 */
class AuthCodeRateLimitTest {

    private static final String PHONE = "19900003333";
    private static final String INTERVAL = "sendInterval";
    private static final String DAILY = "sendDaily";
    private static final String FAIL = "verifyFail";

    /**
     * 通道桩。<b>与 {@link StubCache} 共用同一条 {@code calls} 序列</b> —— 这是为了能断「通道检查排在
     * 配额计数之前」（J7 的那半），分两条列表就证不了顺序。
     */
    private static final class RecordingChannel implements SmsChannel {
        private final List<String> calls;
        private final Map<String, String> lastByScene = new HashMap<>();
        private boolean usable = true;

        RecordingChannel(List<String> calls) {
            this.calls = calls;
        }

        @Override
        public String name() {
            return "recording";
        }

        @Override
        public void ensureUsable() {
            calls.add("ensureUsable");
            if (!usable) {
                Asserts.fail("短信通道未配置");
            }
        }

        @Override
        public void send(String telephone, String scene, String credential) {
            calls.add("send:" + scene + ":" + telephone);
            lastByScene.put(scene, credential);
        }

        String lastCredential(String scene) {
            return lastByScene.get(scene);
        }
    }

    /** 只实现发码/验码路径用到的方法；其余直接抛，防止用例悄悄漂到 DB 分支 */
    private static final class StubCache implements UmsMemberCacheService {
        private final List<String> calls = new ArrayList<>();
        private final RecordingChannel channel = new RecordingChannel(calls);
        /** 键 = scene，值 = 摘要 */
        private final Map<String, String> stored = new HashMap<>();
        private long intervalReturn = 1L;
        private long dailyReturn = 1L;
        private long failReturn = 1L;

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
        public void setAuthCode(String telephone, String scene, String codeHash) {
            calls.add("setAuthCode:" + scene);
            stored.put(scene, codeHash);
        }

        @Override
        public boolean consumeAuthCode(String telephone, String scene, String codeHash) {
            calls.add("consumeAuthCode:" + scene);
            if (!codeHash.equals(stored.get(scene))) {
                return false;
            }
            stored.remove(scene);
            return true;
        }

        @Override
        public void delAuthCode(String telephone, String scene) {
            calls.add("delAuthCode:" + scene);
            stored.remove(scene);
        }

        @Override
        public void delAuthCodeAllScenes(String telephone) {
            calls.add("delAuthCodeAllScenes");
            stored.clear();
        }

        @Override
        public long incrAuthCodeCounter(String telephone, String scene, String counterName, long windowSeconds) {
            calls.add("incr:" + counterName + ":" + windowSeconds + ":" + scene);
            if (INTERVAL.equals(counterName)) {
                return intervalReturn;
            }
            if (DAILY.equals(counterName)) {
                return dailyReturn;
            }
            return failReturn;
        }

        @Override
        public void delAuthCodeCounter(String telephone, String scene, String counterName) {
            calls.add("delCounter:" + counterName + ":" + scene);
        }

        // ===== 批29 第三步：一次性 reset 凭据（键按手机号派生，一枚在途） =====
        /** 存的是「摘要|memberId|ipHash」整串；消费掉即移除 */
        private final Map<String, String> resetTokens = new HashMap<>();
        private final List<String> resetTokenTtls = new ArrayList<>();

        @Override
        public void setResetToken(String telephone, String tokenRecord, long ttlSeconds) {
            calls.add("setResetToken:" + telephone);
            resetTokenTtls.add(String.valueOf(ttlSeconds));
            resetTokens.put(telephone, tokenRecord);
        }

        @Override
        public String consumeResetToken(String telephone, String tokenHash) {
            calls.add("consumeResetToken:" + telephone);
            String stored = resetTokens.get(telephone);
            if (stored == null || !stored.startsWith(tokenHash + "|")) {
                return null; // 🔴 摘要不匹配时绝不能删：否则猜错一次就把人家有效的凭据搞没了
            }
            resetTokens.remove(telephone);
            return stored.substring(tokenHash.length() + 1);
        }

        @Override
        public void delResetToken(String telephone) {
            calls.add("delResetToken:" + telephone);
            resetTokens.remove(telephone);
        }

        boolean hasResetToken(String telephone) {
            return resetTokens.containsKey(telephone);
        }

        String resetTokenTtl() {
            return resetTokenTtls.isEmpty() ? null : resetTokenTtls.get(resetTokenTtls.size() - 1);
        }

        boolean issued() {
            return calls.stream().anyMatch(c -> c.startsWith("setAuthCode"));
        }

        /** 返回某个计数第一次被调用时带的窗口值 */
        long windowOf(String counterName) {
            for (String c : calls) {
                if (c.startsWith("incr:" + counterName + ":")) {
                    return Long.parseLong(c.split(":")[2]);
                }
            }
            throw new AssertionError("没有走到 " + counterName + " 计数器，calls=" + calls);
        }

        String sceneOfLastIssue() {
            for (int i = calls.size() - 1; i >= 0; i--) {
                if (calls.get(i).startsWith("setAuthCode:")) {
                    return calls.get(i).substring("setAuthCode:".length());
                }
            }
            throw new AssertionError("一次码都没发过，calls=" + calls);
        }
    }

    private static UmsMemberServiceImpl service(StubCache cache, int dailyLimit, int maxFail) {
        UmsMemberServiceImpl svc = new UmsMemberServiceImpl();
        ReflectionTestUtils.setField(svc, "memberCacheService", cache);
        ReflectionTestUtils.setField(svc, "smsChannel", cache.channel);
        ReflectionTestUtils.setField(svc, "authCodeSendIntervalSeconds", 60L);
        ReflectionTestUtils.setField(svc, "authCodeDailyLimit", dailyLimit);
        ReflectionTestUtils.setField(svc, "authCodeMaxVerifyFail", maxFail);
        ReflectionTestUtils.setField(svc, "resetTokenTtlSeconds", 900L);
        ReflectionTestUtils.setField(svc, "AUTH_CODE_EXPIRE_SECONDS", 90L); // 字段就是全大写（源码 :51-52）
        return svc;
    }

    private static boolean verify(UmsMemberServiceImpl svc, String code, String scene) {
        return Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(svc, "verifyAuthCode", code, PHONE, scene));
    }

    @Test
    void firstRequestWithinWindowIssuesCode() {
        // 阳性对照：窗口内第一次必须真发码，否则后面所有"被拒"断言都没有意义
        StubCache cache = new StubCache();
        service(cache, 10, 5).sendAuthCode(PHONE, null);
        String code = cache.channel.lastCredential(AuthCodeScene.REGISTER);
        assertNotNull(code, "通道没收到码 ⇒ 这条链路压根没投递，后面的断言都是空的");
        assertEquals(6, code.length(), "6 位数字码：" + code);
        assertTrue(cache.issued(), cache.calls.toString());
        assertEquals(60L, cache.windowOf(INTERVAL), "间隔窗口取配置值，不能写死在代码里");
        assertEquals(86400L, cache.windowOf(DAILY), "当日窗口应当是一天");
        // scene=null ⇒ 必须落回 register（H5 现在就是这么打的，不能因为加了参数就把它打死）
        assertEquals(AuthCodeScene.REGISTER, cache.sceneOfLastIssue(), "不传 scene 时的默认值");
    }

    /**
     * 🔴 J7 的门禁那半：通道缺席时<b>明确失败</b>，而且<b>排在配额之前</b> ——
     * 顺序错了的话，运营还没配通道，用户每点一次就在烧当日那 10 次机会（且第 11 次会变成「已达上限」这种误导性失败）。
     */
    @Test
    void channelIsCheckedBeforeQuota() {
        StubCache cache = new StubCache();
        cache.channel.usable = false;
        ApiException e = assertThrows(ApiException.class, () -> service(cache, 10, 5).sendAuthCode(PHONE, null));
        assertTrue(e.getMessage().contains("通道"), e.getMessage());
        assertFalse(cache.issued(), "通道不可用时不得发码：" + cache.calls);
        assertFalse(cache.calls.stream().anyMatch(c -> c.startsWith("incr:")),
                "🔴 撞通道墙之前就已经 incr ⇒ 配额被一个根本没发出去的请求烧掉：" + cache.calls);
    }

    @Test
    void sceneFlowsIntoKeyAndCounters() {
        StubCache cache = new StubCache();
        service(cache, 10, 5).sendAuthCode(PHONE, AuthCodeScene.PWD_RESET);
        assertEquals(AuthCodeScene.PWD_RESET, cache.sceneOfLastIssue(), cache.calls.toString());
        assertTrue(cache.calls.contains("incr:" + INTERVAL + ":60:" + AuthCodeScene.PWD_RESET),
                "🔴 计数器不带 scene ⇒ 注册侧试错会烧掉改密侧配额：" + cache.calls);
    }

    /** 🔴 存储必须换摘要：桩里躺着的若是明文码，说明"能读 Redis 就能改任意账号密码"那条雷还在。 */
    @Test
    void storedValueIsADigestNotThePlainCode() {
        StubCache cache = new StubCache();
        service(cache, 10, 5).sendAuthCode(PHONE, AuthCodeScene.REGISTER);
        String code = cache.channel.lastCredential(AuthCodeScene.REGISTER);
        String stored = cache.stored.get(AuthCodeScene.REGISTER);
        assertNotNull(stored);
        assertThrows(AssertionError.class, () -> assertEquals(code, stored), "等值断言现在应当失败");
        assertFalse(stored.equals(code));
        assertEquals(64, stored.length(), "SHA-256 十六进制是 64 位，实际=" + stored);
        assertTrue(stored.matches("[0-9a-f]{64}"), stored);
        assertEquals(AuthCodeDigest.of(code, PHONE, AuthCodeScene.REGISTER), stored, "摘要拼接式必须与校验侧同一处");
    }

    @Test
    void secondRequestWithinIntervalIsRejectedWithoutIssuing() {
        StubCache cache = new StubCache();
        cache.intervalReturn = 2L;
        ApiException e = assertThrows(ApiException.class, () -> service(cache, 10, 5).sendAuthCode(PHONE, null));
        assertTrue(e.getMessage().contains("频繁"), e.getMessage());
        assertFalse(cache.issued(), "被间隔挡下时不得再发码：" + cache.calls);
    }

    @Test
    void dailyLimitRejectsTheRequestRightAfterTheThreshold() {
        StubCache cache = new StubCache();
        cache.dailyReturn = 11L;   // 上限 10
        ApiException e = assertThrows(ApiException.class, () -> service(cache, 10, 5).sendAuthCode(PHONE, null));
        assertTrue(e.getMessage().contains("上限"), e.getMessage());
        assertFalse(cache.issued(), "超限那次不得真的发出第 11 枚码：" + cache.calls);
    }

    @Test
    void rightCodeIsConsumedOnceAndFailCounterIsCleared() {
        // 一次性消费：成功后该场景的凭据消失 + 清失败计数，同一个码第二次用必须失败
        StubCache cache = new StubCache();
        cache.stored.put(AuthCodeScene.REGISTER, AuthCodeDigest.of("123456", PHONE, AuthCodeScene.REGISTER));
        UmsMemberServiceImpl svc = service(cache, 10, 5);

        assertTrue(verify(svc, "123456", AuthCodeScene.REGISTER));
        assertTrue(cache.calls.contains("consumeAuthCode:" + AuthCodeScene.REGISTER), cache.calls.toString());
        assertTrue(cache.calls.contains("delCounter:" + FAIL + ":" + AuthCodeScene.REGISTER), cache.calls.toString());
        assertNull(cache.stored.get(AuthCodeScene.REGISTER), "码必须已作废");
        assertFalse(verify(svc, "123456", AuthCodeScene.REGISTER), "同一个码不能再用第二次");
    }

    @Test
    void reachingFailCapInvalidatesTheCode() {
        StubCache cache = new StubCache();
        cache.stored.put(AuthCodeScene.REGISTER, AuthCodeDigest.of("123456", PHONE, AuthCodeScene.REGISTER));
        cache.failReturn = 5L; // 上限 5
        UmsMemberServiceImpl svc = service(cache, 10, 5);

        assertFalse(verify(svc, "000000", AuthCodeScene.REGISTER));
        assertTrue(cache.calls.contains("delAuthCode:" + AuthCodeScene.REGISTER),
                "试错到封顶却不删码 = 6 位数字可以在有效期内跑完：" + cache.calls);
        assertTrue(cache.calls.contains("delCounter:" + FAIL + ":" + AuthCodeScene.REGISTER), cache.calls.toString());
    }

    @Test
    void unknownSceneIsRejectedNotSilentlyDefaulted() {
        StubCache cache = new StubCache();
        ApiException e = assertThrows(ApiException.class, () -> service(cache, 10, 5).sendAuthCode(PHONE, "admin-reset"));
        assertTrue(e.getMessage().contains("场景"), e.getMessage());
        assertFalse(cache.issued(), "未知场景不得发码：" + cache.calls);
    }
}
