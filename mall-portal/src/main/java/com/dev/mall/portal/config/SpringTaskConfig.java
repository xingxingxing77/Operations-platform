package com.dev.mall.portal.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 定时任务相关配置
 */
@Configuration
@EnableScheduling
public class SpringTaskConfig {

    /**
     * 🔴 批343 · A18（台账 `plan/09` §6 A 段 18 行）：Boot 缺省调度池是**单线程**
     * （{@code TaskSchedulingProperties} 缺省 poolSize=1）⇒ 本仓五个 {@code @Scheduled} 方法
     * 共用一条线：一个慢扫（订单超时取消）能把秒杀 60 s 兜底撤单扫饿死 ——
     * 而那个扫是 broker 挂掉时唯一的订单回补路径。
     *
     * <p>池大小 = 当前 {@code @Scheduled} 方法数（5：评论扫描 / 订单超时取消 /
     * 秒杀预热 / 秒杀撤单扫 / 秒杀校对扫）⇒ 任一方法不再阻塞其它方法。
     * ⛔ 别调回 1（那等于回到饿死形状）；**新增 {@code @Scheduled} 方法要同步 +1 并重跑判据**
     * （{@code SpringTaskConfigSchedulerTest} 把数字钉在 5 上）。
     *
     * <p>并发面的边界（随池一起放大的那部分）：五个任务之间原先是"串行"的，现在可能并行 ⇒
     * 已复核互斥关系：秒杀校对在开窗期只报不写（批336）、秒杀撤单扫与订单超时扫按
     * {@code order_type} 不相交、评论扫描与其余无交集；预热写发生在开场前、校对只读发生在窗内，
     * 二者并发最多读到中间态，不产生第二次写。
     */
    @Bean
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(5);
        scheduler.setThreadNamePrefix("mall-task-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);
        return scheduler;
    }
}
