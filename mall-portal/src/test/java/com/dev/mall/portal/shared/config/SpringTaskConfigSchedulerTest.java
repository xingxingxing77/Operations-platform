package com.dev.mall.portal.shared.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证六个 {@code @Scheduled} 定时任务不共用单线程调度池。
 *
 * <p>改前 {@code SpringTaskConfig} 只有 {@code @EnableScheduling}，Spring Boot 默认调度池只有 1 条线程，
 * 一个慢任务（订单超时取消）就能把秒杀 60 秒兜底撤单任务（消息队列故障时唯一的补单手段）饿死。
 * 本测试分两部分：① 配置断言 —— 池大小等于 {@code @Scheduled} 方法数（当前为 6）；
 * ② 行为断言 —— 用栅栏要求两枚任务同时开跑，单线程池下第二枚永远等不到线程，这条必然失败（即饿死本身）。
 *
 * <p>不启动容器：直接用 {@code AnnotationConfigApplicationContext}（不走 Boot 自动装配，
 * 顺带验证「只认自定义池、否则退回单线程」这条装配选择）。
 */
class SpringTaskConfigSchedulerTest {

    @Test
    @DisplayName("A18 配置格：调度器必须是自定义池（core=6 = @Scheduled 方法数），不是缺省单线程")
    void schedulerPoolMatchesScheduledMethodCount() {
        try (AnnotationConfigApplicationContext ctx =
                     new AnnotationConfigApplicationContext(SpringTaskConfig.class)) {
            ThreadPoolTaskScheduler scheduler = ctx.getBean(ThreadPoolTaskScheduler.class);

            assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize())
                    .as("池大小须等于 @Scheduled 方法数（现为 6）；新增定时任务要同步改并重跑本判据")
                    .isEqualTo(6);
        }
    }

    @Test
    @DisplayName("A18 行为格：一个阻塞任务不许饿死另一个 —— 两枚任务必须能同时在跑")
    void aBlockedTaskDoesNotStarveAnotherTask() throws Exception {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext(
                SpringTaskConfig.class, BlockingPair.class);
        try {
            BlockingPair pair = ctx.getBean(BlockingPair.class);

            // 栅栏：两枚 fixedDelay 任务启动后各占一条线程（其中一条会阻塞在 release 上）。
            //    池大小为 1 时，先拿到线程的那条把线占死，第二枚永远进不来，bothStarted 到不了 0。
            assertThat(pair.bothStarted.await(3, TimeUnit.SECONDS))
                    .as("单线程池的形状：一条线被阻塞任务占死，另一枚任务干等 —— 秒杀撤单扫被饿死就是这个形状")
                    .isTrue();
        } finally {
            ctx.getBean(BlockingPair.class).release.countDown();
            ctx.close();
        }
    }

    /** 两枚 fixedDelay 任务夹具：启动时各执行一次，都阻塞直到 release 放行 */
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
