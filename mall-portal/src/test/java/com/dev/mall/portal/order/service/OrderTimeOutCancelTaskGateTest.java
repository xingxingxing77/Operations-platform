package com.dev.mall.portal.order.service;

import com.dev.mall.portal.ops.component.OrderTimeOutCancelTask;

import com.dev.mall.portal.order.service.OmsPortalOrderService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 超时订单自动取消的兜底定时器：注册与执行完全由配置控制。
 * 不启动 Spring Boot 容器，只验证「配了 true 才有 bean，没配就没 bean」——
 * {@code @Scheduled} 只在宿主类是 bean 时才会被调度（历史缺陷正是宿主类的
 * {@code @Component} 被注释掉，导致 {@code @Scheduled} 静默失效、定时器从不执行），
 * 所以 bean 的存在性就是这条链路的开关。
 *
 * <p>关闭的那一半同样要验证：{@code application.yml} 默认值是 false，集成测试用
 * {@code @ActiveProfiles("it")} 拿到的就是这个默认值 ⇒ 测试执行期间不会有十分钟一次的
 * 扫描把测试数据里的订单取消掉。开关从「手工注释注解」改成「由配置控制」后，
 * 配置决定行为，必须用断言验证而不是想当然相信。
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
