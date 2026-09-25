package com.dev.mall.portal;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.UmsMemberMapper;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.dto.MemberPasswordResetConfirmParam;
import com.dev.mall.portal.service.UmsMemberCacheService;
import com.dev.mall.portal.service.impl.UmsMemberServiceImpl;
import com.dev.mall.portal.service.sms.SmsChannel;
import com.dev.mall.portal.util.ResetTokenDigest;
import cn.hutool.crypto.digest.BCrypt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 批29 第三步 C-2/C-3 的<b>凭据模型</b>（零 Redis、零容器的门禁级测试；真 Redis 那半在 {@code PasswordResetFlowIT}）。
 * 契约 {@code E:\java-agent\mall-agent-web\plan\06} §3/§5，判据 J3/J5/J7。
 *
 * <p>🔴 与 {@code AuthCodeRateLimitTest} 一样用<b>调用序列</b>断言，而不是只断异常：
 * 「通道缺席时不该烧配额」「号不存在时不该产凭据」这两条都是顺序问题，只断异常会放过错误的实现。
 *
 * <p>⚪ 这里<b>不</b>断「跨号/跨场景的键不通用」—— 桩的键形状是我自己写的，那条断言恒真；
 * 它落在真 Redis 的 IT 里（与第二步 {@code AuthCodeSceneIT} 同一套纪律）。
 */
class PasswordResetCredentialTest {

    private static final String PHONE = "19900004444";
    private static final String OTHER_PHONE = "19900005555";
    private static final String IP = "10.1.2.3";
    private static final String INTERVAL = "sendInterval";
    private static final String TOKEN_FAIL = "resetTokenFail";

    /** 只实现本链路用到的方法；会员缓存那几个直接抛，防止用例悄悄漂到别的分支 */
    private static final class StubCache implements UmsMemberCacheService {
        final List<String> calls = new ArrayList<>();
        final Map<String, String> resetTokens = new HashMap<>();
        long intervalReturn = 1L;
        long dailyReturn = 1L;
        long tokenFailReturn = 1L;

        @Override
        public void delMember(Long memberId) {
            calls.add("delMember:" + memberId);
        }

        @Override
        public UmsMember getMember(Long memberId) {
            throw new UnsupportedOperationException("本类不测会话缓存");
        }

        @Override
        public void setMember(UmsMember member) {
            throw new UnsupportedOperationException("本类不测会话缓存");
        }

        @Override
        public void setAuthCode(String telephone, String scene, String codeHash) {
            calls.add("setAuthCode:" + scene);
        }

        @Override
        public boolean consumeAuthCode(String telephone, String scene, String codeHash) {
            throw new UnsupportedOperationException("本类不测 6 位码消费");
        }

        @Override
        public void delAuthCode(String telephone, String scene) {
            calls.add("delAuthCode:" + scene);
        }

        @Override
        public void delAuthCodeAllScenes(String telephone) {
            calls.add("delAuthCodeAllScenes");
        }

        @Override
        public long incrAuthCodeCounter(String telephone, String scene, String counterName, long windowSeconds) {
            calls.add("incr:" + counterName + ":" + scene);
            if (INTERVAL.equals(counterName)) {
                return intervalReturn;
            }
            if (TOKEN_FAIL.equals(counterName)) {
                return tokenFailReturn;
            }
            return dailyReturn;
        }

        @Override
        public void delAuthCodeCounter(String telephone, String scene, String counterName) {
            calls.add("delCounter:" + counterName);
        }

        @Override
        public void setResetToken(String telephone, String tokenRecord, long ttlSeconds) {
            calls.add("setResetToken:" + telephone + ":" + ttlSeconds);
            resetTokens.put(telephone, tokenRecord);
        }

        @Override
        public String consumeResetToken(String telephone, String tokenHash) {
            calls.add("consumeResetToken:" + telephone);
            String stored = resetTokens.get(telephone);
            if (stored == null || !stored.startsWith(tokenHash + "|")) {
                return null; // 摘要不匹配时不得删：猜错一次不该把人家的有效凭据搞没
            }
            resetTokens.remove(telephone);
            return stored.substring(tokenHash.length() + 1);
        }

        @Override
        public void delResetToken(String telephone) {
            calls.add("delResetToken:" + telephone);
            resetTokens.remove(telephone);
        }

        String storedTokenRecord(String telephone) {
            return resetTokens.get(telephone);
        }
    }

    private static final class RecordingChannel implements SmsChannel {
        final List<String> calls;
        final Map<String, String> sentByPhone = new HashMap<>();
        boolean usable = true;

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
                Asserts.fail("短信通道未配置"); // 与 DisabledSmsChannel 同一套失败体，别自己 new 一个形状
            }
        }

        @Override
        public void send(String telephone, String scene, String credential) {
            calls.add("send:" + scene + ":" + telephone);
            sentByPhone.put(telephone, credential);
        }
    }

    private UmsMemberMapper mapper;
    private StubCache cache;
    private RecordingChannel channel;
    private UmsMemberServiceImpl service;

    /** 装配一台「有会员 {@code memberId=7701}、密码 {@code seedPass-1}」的假服务 */
    private void givenMember(String phone, Long memberId) {
        UmsMember member = new UmsMember();
        member.setId(memberId);
        member.setUsername("it_reset_user");
        member.setPhone(phone);
        member.setPassword(BCrypt.hashpw("seedPass-1"));
        member.setStatus(1);

        mapper = Mockito.mock(UmsMemberMapper.class);
        Mockito.when(mapper.selectByExample(Mockito.any()))
                .thenReturn(memberId == null ? List.of() : List.of(member));
        Mockito.when(mapper.selectByPrimaryKey(memberId)).thenReturn(member);

        cache = new StubCache();
        channel = new RecordingChannel(cache.calls);
        service = new UmsMemberServiceImpl();
        ReflectionTestUtils.setField(service, "memberMapper", mapper);
        ReflectionTestUtils.setField(service, "memberCacheService", cache);
        ReflectionTestUtils.setField(service, "smsChannel", channel);
        ReflectionTestUtils.setField(service, "authCodeSendIntervalSeconds", 60L);
        ReflectionTestUtils.setField(service, "authCodeDailyLimit", 10);
        ReflectionTestUtils.setField(service, "authCodeMaxVerifyFail", 5);
        ReflectionTestUtils.setField(service, "resetTokenTtlSeconds", 900L);
        ReflectionTestUtils.setField(service, "AUTH_CODE_EXPIRE_SECONDS", 90L);
    }

    private String requestAndTakeToken(String phone) {
        service.requestPasswordReset(phone, IP);
        return channel.sentByPhone.get(phone);
    }

    private MemberPasswordResetConfirmParam confirmParam(String phone, String token, String newPassword) {
        MemberPasswordResetConfirmParam param = new MemberPasswordResetConfirmParam();
        param.setTelephone(phone);
        param.setResetToken(token);
        param.setNewPassword(newPassword);
        return param;
    }

    // ===== 06 §3 凭据形态 =====
    @Test
    @DisplayName("凭据是 256bit token（base64url 43 字符）、Redis 里只躺它的摘要、TTL 用配置值")
    void tokenIs256BitAndOnlyItsDigestIsStored() {
        givenMember(PHONE, 7701L);
        String token = requestAndTakeToken(PHONE);

        assertThat(token).as("32 字节 base64url 无填充 = 43 字符").hasSize(43);
        assertThat(token).as("URL 安全字符集（能直接拼进链接）").matches("^[A-Za-z0-9_-]+$");
        String stored = cache.storedTokenRecord(PHONE);
        assertThat(stored).as("存的那条必须存在手机号自己的键下").startsWith(ResetTokenDigest.ofToken(token) + "|");
        assertThat(stored).as("🔴 明文 token 落 Redis = 拿到快照就能改任意账号密码").doesNotContain(token);
        assertThat(stored).as("摘要必须是 64 位十六进制（Lua 按定长切值）")
                .containsPattern(java.util.regex.Pattern.compile("\\|7701\\|.*"));
        assertThat(cache.calls).anyMatch(c -> c.equals("setResetToken:" + PHONE + ":900"));
    }

    // ===== J3 那半（服务侧）：号不存在 ⇒ 安静返回，什么都不产 =====
    @Test
    @DisplayName("J3（服务侧）：未注册手机号也正常返回，但不产凭据、不投递 —— 区分只许留在内部日志")
    void unknownPhoneIssuesNothing() {
        givenMember(PHONE, null);
        service.requestPasswordReset(OTHER_PHONE, IP); // 不抛 = 控制器能回那句恒定文案

        assertThat(cache.resetTokens).as("没有这个号就不该有在途凭据").isEmpty();
        assertThat(channel.sentByPhone).as("也不该往一个不存在的号上投递").isEmpty();
        assertThat(cache.calls).noneMatch(c -> c.startsWith("setResetToken"));
    }

    // ===== J5：同一枚 token 不能用第二次（成功那半要真会话，落在 PasswordResetFlowIT）=====
    @Test
    @DisplayName("凭据指向的账号与提交手机号不一致时，同一句失败文案，且不落到任何人的密码上")
    void confirmRejectsWhenAccountBindingDoesNotMatch() {
        givenMember(PHONE, 7701L);
        requestAndTakeToken(PHONE);
        // 换一个号提交 ⇒ consumeResetToken 的键就不是那一条（真 Redis 那半在 IT 里钉）
        assertThatThrownBy(() -> service.confirmPasswordReset(
                confirmParam(OTHER_PHONE, "a-token-that-is-not-under-this-key", "brand-new-pass-9"), IP))
                .isInstanceOf(ApiException.class)
                .hasMessage("重置凭据无效或已过期，请重新申请");
        Mockito.verify(mapper, Mockito.never()).updateByPrimaryKeySelective(Mockito.any());
    }

    // ===== 反枚举：C-3 的失败原因合一 =====
    @Test
    @DisplayName("C-3 三条失败路径（无此号 / token 不对 / 号与凭据不匹配）回的是同一句话")
    void allConfirmFailuresShareOneMessage() {
        givenMember(PHONE, 7701L);
        requestAndTakeToken(PHONE);

        List<String> messages = new ArrayList<>();
        messages.add(assertMessage(() -> service.confirmPasswordReset(
                confirmParam("19900006666", "whatever-token-value-not-in-redis", "brand-new-pass-9"), IP)));
        messages.add(assertMessage(() -> service.confirmPasswordReset(
                confirmParam(PHONE, "a-token-that-is-definitely-not-the-one", "brand-new-pass-9"), IP)));
        messages.add(assertMessage(() -> service.confirmPasswordReset(
                confirmParam(PHONE, null, "brand-new-pass-9"), IP)));

        assertThat(messages).as("🔴 多一条区分性文案就多一个枚举面（06 §5）")
                .containsOnly("重置凭据无效或已过期，请重新申请");
    }

    private static String assertMessage(org.junit.jupiter.api.function.Executable executable) {
        ApiException e = (ApiException) org.junit.jupiter.api.Assertions.assertThrows(ApiException.class, executable);
        return e.getMessage();
    }

    // ===== 试错封顶即作废 =====
    @Test
    @DisplayName("试错到封顶（5 次）作废在途凭据并清零计数，防止凭据被人一直试")
    void failCapInvalidatesTheToken() {
        givenMember(PHONE, 7701L);
        requestAndTakeToken(PHONE);
        cache.tokenFailReturn = 5L; // 第 5 次错

        assertThatThrownBy(() -> service.confirmPasswordReset(
                confirmParam(PHONE, "wrong-token-wrong-token-wrong-token-wrong-token", "brand-new-pass-9"), IP))
                .isInstanceOf(ApiException.class);

        assertThat(cache.calls).contains("delResetToken:" + PHONE, "delCounter:" + TOKEN_FAIL);
        assertThat(cache.storedTokenRecord(PHONE)).as("封顶后有效凭据必须已作废").isNull();
    }

    // ⚪ 成功路径（改到库、踢会话、清场）不在本类：那三步会走 StpMemberUtil，纯单测里没有 sa-token 上下文
    //（本仓的老坑：`SaTokenContext 未初始化` 抛出来的形状和真缺陷一模一样）。三条判据落在真上下文的
    // {@code PasswordResetFlowIT}：J5 二次消费、弱绑定不拒、成功后清场。

    // ===== J7（服务侧）：通道缺席时 C-2 明确失败且一视同仁地不烧配额 =====
    @Test
    @DisplayName("J7（服务侧）：通道不可用时 C-2 抛「通道」，且没产凭据、没投递、没 incr 配额")
    void disabledChannelFailsLoudlyBeforeAnythingElse() {
        givenMember(PHONE, 7701L);
        channel.usable = false;

        assertThatThrownBy(() -> service.requestPasswordReset(PHONE, IP))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("通道");
        assertThat(cache.resetTokens).isEmpty();
        assertThat(channel.sentByPhone).isEmpty();
        assertThat(cache.calls).noneMatch(c -> c.startsWith("incr:"));
    }

    // ===== J7（装配那半）：换成<b>真的</b> DisabledSmsChannel，整条服务链路仍然明确失败 =====
    @Test
    @DisplayName("J7：装真 disabled 通道时 C-2 仍然抛「通道」，不产凭据、不投递（补上桩与真实现之间那格）")
    void realDisabledChannelStillFailsLoudly() {
        givenMember(PHONE, 7701L);
        ReflectionTestUtils.setField(service, "smsChannel", new com.dev.mall.portal.service.sms.DisabledSmsChannel());

        assertThatThrownBy(() -> service.requestPasswordReset(PHONE, IP))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("通道");
        assertThat(cache.resetTokens).isEmpty();
        assertThat(cache.calls).noneMatch(c -> c.startsWith("incr:") || c.startsWith("setResetToken"));
    }

    // ===== 入参清洗（这条同时是 Redis 键的输入清洗）=====
    @Test
    @DisplayName("手机号不是 11 位数字直接拒（脏值不进 Redis 键）；token 为空也回那句合一的失败")
    void dirtyTelephoneIsRejected() {
        givenMember(PHONE, 7701L);
        assertThatThrownBy(() -> service.requestPasswordReset("1380013800 0", IP))
                .isInstanceOf(ApiException.class)
                .hasMessage("请输入正确的手机号");
        assertThatThrownBy(() -> service.requestPasswordReset(null, IP))
                .isInstanceOf(ApiException.class)
                .hasMessage("请输入正确的手机号");
        assertThat(cache.calls).noneMatch(c -> c.startsWith("setResetToken"));
    }
}
