package com.dev.mall.portal.shared.config;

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
     * 定时任务调度线程池。
     *
     * <p>Spring Boot 缺省调度池是单线程（{@code TaskSchedulingProperties} 缺省 poolSize=1），
     * 本模块五个 {@code @Scheduled} 方法会共用一条线程：一个慢任务（订单超时取消扫描）
     * 能把秒杀 60 秒兜底撤单扫描饿死——而那个扫描是消息中间件不可用时唯一的订单回补路径。
     *
     * <p>池大小等于当前 {@code @Scheduled} 方法数（6：评论扫描 / 订单超时取消 / 自动确认收货 /
     * 秒杀预热 / 秒杀撤单扫描 / 秒杀校对扫描），保证任一方法不再阻塞其它方法。
     * 不要调回 1（那等于回到饿死状态）；新增 {@code @Scheduled} 方法时要同步把池大小加 1
     * （{@code SpringTaskConfigSchedulerTest} 断言该值为 6）。
     *
     * <p>并发边界（随池一起引入）：五个任务从原来的串行变为可能并行，相互关系已确认无写冲突——
     * 秒杀校对在开窗期内只上报不写入；秒杀撤单扫描与订单超时扫描按 {@code order_type} 处理不同订单，互不相交；
     * 评论扫描与其余任务无交集；秒杀预热的写入发生在开场前、校对的只读发生在场次窗口内，
     * 二者并发时最多读到中间状态，不会产生第二次写入。
     */
    @Bean
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(6);
        scheduler.setThreadNamePrefix("mall-task-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);
        return scheduler;
    }
}
