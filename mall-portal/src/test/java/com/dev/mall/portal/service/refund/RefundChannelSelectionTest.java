package com.dev.mall.portal.service.refund;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 退款通道的**接线**判据：哪一档配置拿到哪一枚实现。
 *
 * <p>🔴 钉的是安全边界不是便利：{@code local} 桩永远只在 {@code mall.refund.channel=local} 时存在，
 * 而 {@code application.yml} 基线是 {@code alipay} ⇒ prod/compose 不改配置就拿不到「一句假成功就把
 * {@code refund_status} 写成 1」的那枚 bean。反向那一半（默认没有桩）比正向那一半更值得断。
 */
class RefundChannelSelectionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            // AlipayRefundChannel 要注入 AlipayClient（真上下文里由 AlipayClientConfig 给），这里给个 mock，
            // 为的是让「选哪枚实现」这件事不被依赖缺失干扰
            .withBean(com.alipay.api.AlipayClient.class, () -> org.mockito.Mockito.mock(com.alipay.api.AlipayClient.class))
            // 批297：真通道还多一份 AlipayConfig（凭据就绪守卫读的就是它，见 AlipayRefundChannel.unconfiguredCredentials）。
            // 这里给一个四格全空的实例 ⇒ 本类只断「选到的是哪枚 bean」，不叫真通道的 ensureUsable()，所以空值不影响判据。
            .withBean(com.dev.mall.portal.config.AlipayConfig.class, com.dev.mall.portal.config.AlipayConfig::new)
            .withUserConfiguration(AlipayRefundChannel.class, LocalStubRefundChannel.class);

    @Test
    @DisplayName("默认（不配 mall.refund.channel）⇒ 只有真通道，桩不存在")
    void defaultsToTheRealChannel() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(RefundChannel.class);
            assertThat(context).hasSingleBean(AlipayRefundChannel.class);
            assertThat(context).doesNotHaveBean(LocalStubRefundChannel.class);
            assertThat(context.getBean(RefundChannel.class).name()).isEqualTo("alipay");
        });
    }

    @Test
    @DisplayName("显式 alipay ⇒ 同样拿不到桩")
    void explicitAlipayAlsoExcludesTheStub() {
        runner.withPropertyValues("mall.refund.channel=alipay").run(context -> {
            assertThat(context).hasSingleBean(AlipayRefundChannel.class);
            assertThat(context).doesNotHaveBean(LocalStubRefundChannel.class);
        });
    }

    @Test
    @DisplayName("channel=local ⇒ 只有桩，且它不需要任何支付宝凭据就能用")
    void localChannelReplacesTheRealOne() {
        runner.withPropertyValues("mall.refund.channel=local").run(context -> {
            assertThat(context).hasSingleBean(LocalStubRefundChannel.class);
            assertThat(context).doesNotHaveBean(AlipayRefundChannel.class);
            RefundChannel channel = context.getBean(RefundChannel.class);
            assertThat(channel.name()).isEqualTo("local");
            channel.ensureUsable();   // 真通道在这一步会抛「alipay.refund.enabled=false」，桩不会
        });
    }
}
