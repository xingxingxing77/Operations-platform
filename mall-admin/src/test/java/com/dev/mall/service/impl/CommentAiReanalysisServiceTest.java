package com.dev.mall.service.impl;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.feign.PortalCommentAiClient;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批76a · 重分析代理的**异步**口径（判据②：代理口响应 ≪ 一次模型往返）。
 *
 * <p>为什么这条必须有牙：portal 侧那次重分析要等一个完整的模型往返（28~50 s）。若把它写成同步，
 * 接口照样"能跑通"、列表那六列照样会翻 —— 只有**时间**能把它与异步区分开。所以这里让假客户端
 * 一直挂到测试松手，并同时量两件事：
 * <ol>
 *   <li>{@code submit} 的耗时应远小于客户端挂起的时间（同步实现会在这里等满）；</li>
 *   <li>客户端被调用的**线程名**是后台线程（不是调用方那条）。</li>
 * </ol>
 * 两条都断，是因为单看时间可能被"恰好很快"蒙对，单看线程名可能被"扔进池子但仍在同线程等"蒙对。
 */
class CommentAiReanalysisServiceTest {

    @Test
    void submitReturnsImmediatelyWhileThePortalCallIsStillBlocking() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> threadName = new AtomicReference<>();
        // ⚠️ 批259 起本接口有两个方法（reanalyze + replySuggestion）⇒ 原先那个 lambda 写法不成立了
        //    （它依赖"单抽象方法"）。replySuggestion 在本测试里**不该被调用**，所以直接抛：
        //    被调用就是链走错门，会让本测试红，而不是静默通过。
        PortalCommentAiClient blocking = new PortalCommentAiClient() {
            @Override
            public CommonResult<Map<String, Object>> reanalyze(Long commentId) {
                threadName.set(Thread.currentThread().getName());
                entered.countDown();
                try {
                    release.await(3, TimeUnit.SECONDS);   // 同步实现会在这里把 submit 一起挂住
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return CommonResult.success(Map.of("commentId", commentId, "analyzed", true));
            }

            @Override
            public CommonResult<Map<String, Object>> replySuggestion(Long commentId) {
                throw new AssertionError("重分析测试不该打到回复建议那一跳");
            }
        };

        CommentAiReanalysisServiceImpl service = new CommentAiReanalysisServiceImpl(blocking);
        try {
            long startedAt = System.nanoTime();
            boolean accepted = service.submit(997_301L);
            long submitMillis = (System.nanoTime() - startedAt) / 1_000_000L;

            assertThat(accepted).isTrue();
            assertThat(entered.await(5, TimeUnit.SECONDS)).as("后台线程应当已经开始调用 portal").isTrue();
            assertThat(submitMillis).as("submit 必须立即返回（同步实现会等满客户端那次挂起）").isLessThan(1000L);
            assertThat(threadName.get()).as("portal 那一发必须在后台线程上").startsWith("comment-ai-reanalyze");
        } finally {
            // 先放行再关池：否则 finally 里的 shutdown 会与后台那一发赛跑，日志里留下一条假的"耗时"
            release.countDown();
            service.shutdown();
        }
    }

    @Test
    void nullCommentIdIsNotAccepted() {
        CommentAiReanalysisServiceImpl service = new CommentAiReanalysisServiceImpl(
                new PortalCommentAiClient() {
                    @Override
                    public CommonResult<Map<String, Object>> reanalyze(Long commentId) {
                        return CommonResult.success(Map.of());
                    }

                    @Override
                    public CommonResult<Map<String, Object>> replySuggestion(Long commentId) {
                        throw new AssertionError("同上：这一跳不该被调用");
                    }
                });
        try {
            assertThat(service.submit(null)).isFalse();
        } finally {
            service.shutdown();
        }
    }
}
