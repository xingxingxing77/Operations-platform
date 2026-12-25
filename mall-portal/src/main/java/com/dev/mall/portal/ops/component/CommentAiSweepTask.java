package com.dev.mall.portal.ops.component;

import com.dev.mall.portal.comment.service.CommentAiService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 评价 AI 分析的自愈补扫定时器：把"提交时分析失败"的评价定期重新排队重试。
 *
 * <p>它解决的问题：分析链路有三处失败点（线程池满 / mall-ai 返回非 2xx / 连接失败或超时），
 * 改动前失败只记日志，那条评价此后再没人处理，运维界面上"分析失败"与"分析完但没抽出维度"完全无法区分。
 * 由于分析是可重算的（重跑一条会覆盖同一行，幂等性由条带锁保证），这里选择补扫重试而不建失败记录表，
 * 而且补扫比失败记录多做一件事：它真的会重试。
 *
 * <p>宿主类必须是 Spring bean（注解加在非 bean 类上定时器不会执行），因此沿用
 * {@link OrderTimeOutCancelTask} 的形态：{@code @Component} + 开关注册在
 * {@code portal/config/SpringTaskConfig.java}，与订单超时取消共用同一套任务配置。
 *
 * <p>成本边界：一轮最多取 batch-size（缺省 20）条，且只入队不同步等结果，
 * 单轮耗时就是取候选的一条索引查询加 N 次入队；真正的分析在既有有界线程池里按既有节奏执行。
 * 设计上假设 portal 单进程部署；若要多实例部署需改用数据库侧协调，不在本类范围内。
 */
@Component
public class CommentAiSweepTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(CommentAiSweepTask.class);

    private final CommentAiService commentAiService;
    /**
     * 关闭补扫 = 退化为"只靠提交时那一次触发"。缺省开启，但要清楚：每次真实调用都是一次付费的模型往返
     * （实测单发约 6 秒 / 750 tokens），而"没配上"的候选（老数据、mall-ai 当时不可达）
     * 每轮都会被重新捞起、失败也不做标记，打开它等于一条持续花钱的后台链。
     * 在有失败记录说明"重试到第几次就停"之前，开与不开交由运维通过该开关决定，
     * 代码侧只保证能力可用、把闸留在开关上。
     */
    private final boolean enabled;
    /** 一轮上限与静默期参数放在补扫这一侧，不放 {@code CommentAiService} 构造子：既有测试手工 new 该服务，改构造会连带破坏五处测试夹具。 */
    private final int batchSize;
    private final long quietPeriodMs;
    /**
     * 重试封顶：待分析（PENDING）且已尝试 {@code attempts >= maxAttempts} 次的评价不再被补扫捞起。
     * 缺省 5 对应实际数据中已见到的最高失败次数——再往上就是确定性失败（每发都是一次付费模型往返，约 6 秒 / 750 tokens）；
     * {@code <=0} 表示不封顶。Nacos 配置键 {@code mall.ai.comment-sweep.max-attempts} 可覆盖。
     * 失败记录表尚不存在的未迁移库由 {@code CommentAiService.failLogReady()} 以 fail-open 方式兜底，不在本类探测。
     */
    private final int maxAttempts;

    public CommentAiSweepTask(CommentAiService commentAiService,
                              @Value("${mall.ai.comment-sweep.enabled:true}") boolean enabled,
                              @Value("${mall.ai.comment-sweep.batch-size:20}") int batchSize,
                              @Value("${mall.ai.comment-sweep.quiet-period-ms:300000}") long quietPeriodMs,
                              @Value("${mall.ai.comment-sweep.max-attempts:5}") int maxAttempts) {
        this.commentAiService = commentAiService;
        this.enabled = enabled;
        this.batchSize = batchSize;
        this.quietPeriodMs = quietPeriodMs;
        this.maxAttempts = maxAttempts;
    }

    /**
     * 默认每 5 分钟一轮。用 fixedDelay 而不是 fixedRate：上一轮没结束时不会叠趟。
     * 这里刻意不加分布式锁、不加游标表：候选集本身就是"还没试过的"，重复跑一次只是把同一批评价再排一遍队，
     * 而重复分析同一条是覆盖式写入（幂等），最坏情况只是多调一次链路，不会写坏数据。
     */
    @Scheduled(fixedDelayString = "${mall.ai.comment-sweep.interval-ms:300000}")
    public void sweep() {
        if (!enabled) {
            return;
        }
        try {
            commentAiService.requeueUnanalyzed(batchSize, quietPeriodMs, maxAttempts);
        } catch (Exception e) {
            // 补扫是旁路，不能让异常带崩调度线程（线程一旦被带崩，之后每一轮都不会再执行，就退化成没人管了）
            LOGGER.warn("评价分析补扫这一轮失败（下一轮还会再试）：{}/{}", e.getClass().getSimpleName(),
                    String.valueOf(e.getMessage()));
        }
    }
}
