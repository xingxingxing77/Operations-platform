package com.dev.mall.portal.aftersale.channel;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 退款通道的装配测试：验证哪一档配置加载到哪一枚实现。
 *
 * <p>这里守的是安全边界而不是便利：{@code local} 桩只在 {@code mall.refund.channel=local} 时才存在，
 * 而 {@code application.yml} 的默认值是 {@code alipay}，所以生产或 compose 环境不改配置就拿不到
 * 「不真正调用支付渠道、直接把 {@code refund_status} 写成 1」的那枚桩 bean。
 * 默认配置下拿不到桩这一反向断言，比 {@code local} 下能拿到桩这一正向断言更关键。
 */
class RefundChannelSelectionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            // AlipayRefundChannel 要注入 AlipayClient（真上下文里由 AlipayClientConfig 给），这里给个 mock，
            // 为的是让「选哪枚实现」这件事不被依赖缺失干扰
            .withBean(com.alipay.api.AlipayClient.class, () -> org.mockito.Mockito.mock(com.alipay.api.AlipayClient.class))
            // 真实通道还额外依赖一份 AlipayConfig（支付凭据是否就绪的校验读取的就是它，见 AlipayRefundChannel.unconfiguredCredentials）。
            // 这里给一个四个字段全空的实例：本类只验证选到的是哪枚 bean，不会调用真实通道的 ensureUsable()，所以空值不影响结果。
            .withBean(com.dev.mall.portal.shared.config.AlipayConfig.class, com.dev.mall.portal.shared.config.AlipayConfig::new)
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
