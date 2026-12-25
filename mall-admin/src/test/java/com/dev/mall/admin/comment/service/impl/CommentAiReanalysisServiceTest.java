package com.dev.mall.admin.comment.service.impl;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.client.PortalCommentAiClient;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证评论重分析代理是异步的：{@code submit} 立即返回，portal 调用在后台线程完成。
 *
 * <p>portal 侧的一次重分析要等一个完整的模型往返（约 28~50 秒）。若被写成同步，接口照样"能跑通"、
 * 列表数据也照样更新——只有时间与线程能把它和异步实现区分开。因此这里让假客户端一直阻塞到测试
 * 放行，并同时断言两件事：
 * <ol>
 *   <li>{@code submit} 的耗时应远小于客户端阻塞的时间（同步实现会在这里等满）；</li>
 *   <li>客户端被调用的线程名是后台线程（不是调用方线程）。</li>
 * </ol>
 * 两个断言都保留，是因为单看时间可能被"恰好很快"蒙过，单看线程名可能被"提交进线程池却仍在
 * 同一线程等待"蒙过。
 */
class CommentAiReanalysisServiceTest {

    @Test
    void submitReturnsImmediatelyWhileThePortalCallIsStillBlocking() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> threadName = new AtomicReference<>();
        // 该接口有两个方法（reanalyze + replySuggestion），无法再用 lambda 实现。
        // replySuggestion 在本测试中不应被调用，因此直接抛 AssertionError：
        // 一旦被调用说明链路走错了门，测试应当失败而不是静默通过。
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
            // 先放行再关线程池：否则 finally 里的 shutdown 会与后台那次调用赛跑，日志里留下一条假的"耗时"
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
