package com.dev.mall.portal.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批343 · A18（台账 `plan/09` §6 A 段 18 行）：五个 {@code @Scheduled} 不许共用单线程调度池。
 *
 * <p>改前 {@code SpringTaskConfig} 只有 {@code @EnableScheduling} ⇒ Boot 缺省池 = **1 条线**，
 * 一个慢扫（订单超时取消）能把秒杀 60 s 兜底撤单扫（broker 挂时唯一回补）饿死。
 * 本判据两格：① 配置 pin（池大小 = {@code @Scheduled} 方法数 5）；② 行为面 —— 两枚任务
 * "同时开跑"的栅栏：单线程池下第二枚**永远等不到线程**，本格必红（这就是饿死本身）。
 *
 * <p>零容器：裸 {@code AnnotationConfigApplicationContext}（不走 Boot 自装配，正好把
 * "只认自定义池、否则落回本地单线程"这条装配选择也一并量到）。
 */
class SpringTaskConfigSchedulerTest {

    @Test
    @DisplayName("A18 配置格：调度器必须是自定义池（core=5 = @Scheduled 方法数），不是缺省单线程")
    void schedulerPoolMatchesScheduledMethodCount() {
        try (AnnotationConfigApplicationContext ctx =
                     new AnnotationConfigApplicationContext(SpringTaskConfig.class)) {
            ThreadPoolTaskScheduler scheduler = ctx.getBean(ThreadPoolTaskScheduler.class);

            assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize())
                    .as("池大小须等于 @Scheduled 方法数（现为 5）；新增定时任务要同步改并重跑本判据")
                    .isEqualTo(5);
        }
    }

    @Test
    @DisplayName("A18 行为格：一个阻塞任务不许饿死另一个 —— 两枚任务必须能同时在跑")
    void aBlockedTaskDoesNotStarveAnotherTask() throws Exception {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext(
                SpringTaskConfig.class, BlockingPair.class);
        try {
            BlockingPair pair = ctx.getBean(BlockingPair.class);

            // 🔴 栅栏：两枚 fixedDelay 任务启动即各占一条线（其中一条会阻塞在 release 上）。
            //    池 = 1 时，先拿到线程的那条把线占死 ⇒ 第二枚永远进不来 ⇒ bothStarted 到不了 0。
            assertThat(pair.bothStarted.await(3, TimeUnit.SECONDS))
                    .as("单线程池的形状：一条线被阻塞任务占死，另一枚任务干等 —— 秒杀撤单扫被饿死就是这个形状")
                    .isTrue();
        } finally {
            ctx.getBean(BlockingPair.class).release.countDown();
            ctx.close();
        }
    }

    /** 两枚 fixedDelay 任务（启动时各跑一发，都阻塞到 release 放行） */
    public static class BlockingPair {
        final CountDownLatch bothStarted = new CountDownLatch(2);
        final CountDownLatch release = new CountDownLatch(1);

        @Scheduled(fixedDelay = 3_600_000L)
        public void first() throws InterruptedException {
            bothStarted.countDown();
            release.await(5, TimeUnit.SECONDS);
        }

        @Scheduled(fixedDelay = 3_600_000L)
        public void second() throws InterruptedException {
            bothStarted.countDown();
            release.await(5, TimeUnit.SECONDS);
        }
    }
}
