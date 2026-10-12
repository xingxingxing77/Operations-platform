package com.dev.mall.portal.component;

import com.dev.mall.portal.service.CommentAiService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 批166 · 评价 AI 分析的**自愈补扫**定时器（宿主必须是 bean：本仓栽过一次"注解在不是 bean 的类上 ⇒ 定时器不跑"，
 * 所以这里照 {@link OrderTimeOutCancelTask} 同形 —— {@code @Component} + 开关注射在
 * {@code portal/config/SpringTaskConfig.java:10}，与订单超时取消共用那一套）。
 *
 * <p>🔴 它治的是什么：分析链的三处失败点（线程池满 / mall-ai 回非 2xx / 连不上·超时）改前**只记日志**，
 * 那条评价此后再没人管 ⇒ 运维界面上"分析失败"与"分析完但没抽出维度"完全不可区分。
 * 批165 为这件事出了一份纸面建表单（{@code docs/backend/comment-ai-fail-log-change-order.md}），但
 * {@code docs/decisions.md} **D77** 早就给过一把尺：「**可重算的**失败先不建账，重跑一趟即自愈；账只留给
 * 『业务写必须落账』那一类（D53/D54 的 pms↔ES 链）」。评价分析正是可重算的（重跑一条 = 覆盖同一行，
 * 幂等由批133 的条带锁保证）⇒ 本批按那把尺做补扫，⛔ 不建表、⛔ 不动 DDL，
 * 而且补扫比台账多做一件事：**它真的重试**。
 *
 * <p>⏱️ 成本口径：一轮最多取 {@code batch-size}（缺省 20）条、只排队不同步等结果，
 * 所以这一发的耗时是"取候选"的一条索引查询 + N 次入队；真正的分析在既有有界池里按既有节奏跑。
 * ⚠️ 与批133 同分寸：**假设 portal 单进程**（云机上跑的是中间件不是 JVM）；真要多实例得换 DB 侧协调，那是另一批。
 */
@Component
public class CommentAiSweepTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(CommentAiSweepTask.class);

    private final CommentAiService commentAiService;
    /**
     * 关掉补扫 = 退化成"只靠提交时那一次触发"（即批166 之前的行为）。
     * 🔴 **2026-10-05 用户裁决「补扫开」⇒ 缺省翻 true**（原先刻意是 false，理由见下） —— 这一发定时器每次真调都是**付费的模型往返**（现读数：单发 6.0 s / 750 tokens，
     * {@code docs/api/ai.md} §10），而"没配上"的那批候选（老数据、mall-ai 当时不可达）**每轮都会重新捞、失败也不盖章**
     * ⇒ 打开它 = 一条持续花钱的后台链。没有失败账（{@code docs/backend/comment-ai-fail-log-change-order.md} 还是纸面）
     * ⇒ 也就没有"重试到第几次就停"的依据 ⇒ **开与不开归运维拍**，代码侧只把能力做好、把闸留在开关上。
     */
    private final boolean enabled;
    /** 一轮上限与静默窗口放在**补扫这一侧**（不放 {@code CommentAiService} 构造子：那会打红五处手搓构造的既有测试）。 */
    private final int batchSize;
    private final long quietPeriodMs;
    /**
     * 批323 乙 · **重试封顶**（D82 注记的落地点）：PENDING 欠账 {@code attempts >= maxAttempts} 的评价不再被补扫捞。
     * 🔴 缺省 5 = 现账里已见到的最高 attempts——再往上就是确定性失败（每发都是一次付费模型往返，~6 s / 750 tok）
     * 还在烧钱；<=0 = 不封顶（与批166 行为逐字同）。Nacos 键 {@code mall.ai.comment-sweep.max-attempts} 可覆盖。
     * ⚠️ 未迁移库（失败账表不在）由 {@code CommentAiService.failLogReady()} fail-open 兜住，⛔ 不在这里探。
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
     * 默认每 5 分钟一轮（fixedDelay 不是 fixedRate ⇒ 上一轮没排完不会叠趟）。
     * ⛔ 这里不加分布式锁、不加游标表：候选集本身就是"还没试过的"，重复跑一次只是把同批评价再排一遍队，
     * 而重复分析同一条 = 覆盖（批133 已证幂等），所以最坏情况是多打一次链路，不会写坏数据。
     */
    @Scheduled(fixedDelayString = "${mall.ai.comment-sweep.interval-ms:300000}")
    public void sweep() {
        if (!enabled) {
            return;
        }
        try {
            commentAiService.requeueUnanalyzed(batchSize, quietPeriodMs, maxAttempts);
        } catch (Exception e) {
            // 补扫自己是旁路：⛔ 不许把调度线程带崩（崩了以后每一轮都不会再跑，那就退化成"从没人管过"）
            LOGGER.warn("评价分析补扫这一轮失败（下一轮还会再试）：{}/{}", e.getClass().getSimpleName(),
                    String.valueOf(e.getMessage()));
        }
    }
}
