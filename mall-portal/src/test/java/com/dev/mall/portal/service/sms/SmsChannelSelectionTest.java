package com.dev.mall.portal.service.sms;

import com.dev.mall.common.exception.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 短信通道的<b>接线</b>与<b>重试/降级</b>判据（批29 第三步，契约 06 §6）。
 *
 * <p>🔴 钉的是安全边界不是便利：{@code application.yml} 基线是 {@code disabled} ⇒ 生产不改配置就拿不到
 * 「把凭据打进日志」那枚 {@code logging} 通道。反向那一半（默认没有 logging/aliyun）比正向更值得断 ——
 * 与退款侧 {@code RefundChannelSelectionTest} 同一条理由。
 */
class SmsChannelSelectionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(DisabledSmsChannel.class, LoggingSmsChannel.class, AliyunSmsChannel.class);

    @Test
    @DisplayName("默认（不配 mall.sms.channel）⇒ 只有 disabled，且它一开口就拒（不是静默成功）")
    void defaultsToDisabled() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(SmsChannel.class);
            assertThat(context.getBean(SmsChannel.class)).isInstanceOf(DisabledSmsChannel.class);
            assertThat(context).doesNotHaveBean(LoggingSmsChannel.class);
            assertThat(context).doesNotHaveBean(AliyunSmsChannel.class);
            assertThat(context.getBean(SmsChannel.class).name()).isEqualTo("disabled");
            assertThatThrownBy(() -> context.getBean(SmsChannel.class).ensureUsable())
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("通道");
        });
    }

    @Test
    @DisplayName("显式 disabled ⇒ 同样拿不到 logging（把凭据打进日志这件事必须是一次显式决定）")
    void explicitDisabledStillExcludesLogging() {
        runner.withPropertyValues("mall.sms.channel=disabled").run(context -> {
            assertThat(context).hasSingleBean(DisabledSmsChannel.class);
            assertThat(context).doesNotHaveBean(LoggingSmsChannel.class);
        });
    }

    @Test
    @DisplayName("channel=logging ⇒ 只有 logging；投递留一份可断的记性，凭据不进任何响应")
    void loggingChannelReplacesDisabledAndRecordsTheCredential() {
        runner.withPropertyValues("mall.sms.channel=logging").run(context -> {
            assertThat(context).hasSingleBean(LoggingSmsChannel.class);
            assertThat(context).doesNotHaveBean(DisabledSmsChannel.class);
            LoggingSmsChannel channel = context.getBean(LoggingSmsChannel.class);
            assertThat(channel.name()).isEqualTo("logging");
            assertThat(channel.lastCredential("pwd-reset")).as("没发过就是没有").isNull();
            channel.ensureUsable(); // 本地通道永远可用（正是要它把链路跑到能看形状）
            channel.send("19900001111", "pwd-reset", "abc123");
            assertThat(channel.lastCredential("pwd-reset")).isEqualTo("abc123");
            assertThat(channel.lastCredential("register")).as("按场景各留各的，别互相顶掉").isNull();
        });
    }

    @Test
    @DisplayName("channel=aliyun 但四样凭据没配 ⇒ ensureUsable 直接拒（fail-loud，同 alipay.refund.enabled 口径）")
    void aliyunWithoutCredentialsFailsLoud() {
        runner.withPropertyValues("mall.sms.channel=aliyun").run(context -> {
            assertThat(context).hasSingleBean(AliyunSmsChannel.class);
            assertThat(context).doesNotHaveBean(LoggingSmsChannel.class);
            assertThatThrownBy(() -> context.getBean(SmsChannel.class).ensureUsable())
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("accessKey");
        });
    }

    // ===== 重试与降级（06 §6：重试 3 次指数退避 → 仍失败则计数，并让下一次请求把入口降级）=====
    private static AliyunSmsChannel armed(AtomicInteger attempts) {
        AliyunSmsChannel channel = new AliyunSmsChannel() {
            @Override
            protected void invokeSend(String telephone, String scene, String credential) {
                attempts.incrementAndGet();
                throw new IllegalStateException("通道侧异常（本判据里模拟）");
            }
        };
        ReflectionTestUtils.setField(channel, "accessKeyId", "id");
        ReflectionTestUtils.setField(channel, "accessKeySecret", "secret");
        ReflectionTestUtils.setField(channel, "signName", "签名");
        ReflectionTestUtils.setField(channel, "templateCode", "SMS_1");
        ReflectionTestUtils.setField(channel, "retryBackoffBaseMs", 1L); // 真退避 200/400ms，判据里睡 1ms 就够
        return channel;
    }

    @Test
    @DisplayName("一趟投递失败会重试到 3 次，然后回一句统一的失败（不是把异常原样抛给用户）")
    void sendRetriesThreeTimesThenFails() {
        AtomicInteger attempts = new AtomicInteger();
        AliyunSmsChannel channel = armed(attempts);

        assertThatThrownBy(() -> channel.send("19900001111", "pwd-reset", "token"))
                .isInstanceOf(ApiException.class)
                .hasMessage("短信发送失败，请稍后重试");
        assertThat(attempts.get()).as("🔴 只试一次 = 06 §6 那条退避没落；试 4 次以上 = 在放大故障").isEqualTo(3);
    }

    @Test
    @DisplayName("连续失败到封顶后入口降级：ensureUsable 开始拒，不再每单都撞一次网络")
    void degradesAfterConsecutiveFailures() {
        AtomicInteger attempts = new AtomicInteger();
        AliyunSmsChannel channel = armed(attempts);
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> channel.send("19900001111", "pwd-reset", "token"))
                    .isInstanceOf(ApiException.class);
        }
        assertThat(attempts.get()).isEqualTo(15); // 5 趟 × 3 次
        assertThatThrownBy(channel::ensureUsable)
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("降级");
    }

    @Test
    @DisplayName("🔴 disabled 的 send() 也不可用：跳过 ensureUsable 直接 send 不能变成一条静默的成功")
    void disabledSendAlsoRefuses() {
        DisabledSmsChannel channel = new DisabledSmsChannel();
        assertThatThrownBy(() -> channel.send("19900001111", "register", "123456"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("通道");
    }
}
