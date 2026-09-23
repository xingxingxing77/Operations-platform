package com.dev.mall.portal.component;

import com.dev.mall.portal.service.OmsPortalOrderService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 兜底定时器的门控（D30 代价① 的止血：普通订单超时取消不能再靠「没人跑的这个类」当入口）。
 * 零容器、零 Spring Boot 上下文：只钉「配了 true 才有 bean，没配就没 bean」——
 * {@code @Scheduled} 由宿主类是不是 bean 决定（上一轮的洞正是 {@code //@Component} 让 {@code @Scheduled}
 * 静默失效，见 {@code logs/2026-09-21-BUG-B1-forensics-blocked-env.md}），所以 bean 存在性就是这条链路的开关。
 *
 * <p>🔴 反向那半同样要钉住：{@code application.yml} 基线是 false，IT 用 {@code @ActiveProfiles("it")}
 * 拿到的就是这个基线 ⇒ 断言中途不会有一条十分钟扫描把夹具吃掉。这条从「靠注释掉的注解」换成「靠配置」，
 * 所以配置必须被断言而不是被相信。
 */
class OrderTimeOutCancelTaskGateTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(OmsPortalOrderService.class, () -> mock(OmsPortalOrderService.class))
            .withUserConfiguration(OrderTimeOutCancelTask.class);

    @Test
    @DisplayName("mall.order.timeout-cancel.enabled=true ⇒ 定时器进容器，@Scheduled 才有得跑")
    void registersTaskWhenEnabled() {
        runner.withPropertyValues("mall.order.timeout-cancel.enabled=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(OrderTimeOutCancelTask.class);
        });
    }

    @Test
    @DisplayName("没配（= application.yml 基线 false）⇒ 没有 bean，@Scheduled 不会自己活")
    void staysAbsentWithoutProperty() {
        runner.run(context -> assertThat(context).doesNotHaveBean(OrderTimeOutCancelTask.class));
    }

    @Test
    @DisplayName("显式 false 也不建 bean：prod 想关就改配置，不用再把注解注释掉")
    void staysAbsentWhenExplicitlyDisabled() {
        runner.withPropertyValues("mall.order.timeout-cancel.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(OrderTimeOutCancelTask.class));
    }
}
