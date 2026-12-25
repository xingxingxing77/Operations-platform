package com.dev.mall.admin.comment.service.impl;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.client.PortalCommentAiClient;
import com.dev.mall.admin.comment.service.CommentAiReanalysisService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 重分析异步代理的实现：单线程 + 有界队列（线程形态照 {@code ProductIndexSyncServiceImpl} 的 daemon 线程）。
 *
 * <p>三个刻意的取舍：
 * <ul>
 *   <li><b>单线程</b>：重分析是"一条评价一次模型往返"，并行压向 mall-ai 只会换来 429；
 *       串行还能让同一商品下的聚合重算按顺序执行，不会互相覆盖。</li>
 *   <li><b>有界队列</b>：队列满就<b>当场拒</b>（{@link #submit} 回 false），不无限堆积——
 *       单条要跑 28~50 秒，堆起来的请求用户早就不要了，而且每条都真花模型费用。</li>
 *   <li><b>daemon 线程</b>：不阻止 JVM 退出；{@link PreDestroy} 里再兜底关闭一次。</li>
 * </ul>
 *
 * <p>失败<b>只记日志</b>：portal 侧失败（模型 429/超时/内容不合规）已经把"分析过但没分析成"
 * 写进评价的 ai_* 列形态里了，后台不需要再记一份失败记录；这条链路的可观测面是日志 + 列表那几列。
 */
@Service
public class CommentAiReanalysisServiceImpl implements CommentAiReanalysisService {

    private static final Logger LOGGER = LoggerFactory.getLogger(CommentAiReanalysisServiceImpl.class);

    /** 待处理上界：单条要跑 28~50 s，够挡住一次误点连击；再满就当场拒并留一行日志。 */
    static final int QUEUE_CAPACITY = 32;

    private final PortalCommentAiClient client;
    private final ExecutorService executor;

    public CommentAiReanalysisServiceImpl(PortalCommentAiClient client) {
        this.client = client;
        this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                runnable -> {
                    Thread thread = new Thread(runnable, "comment-ai-reanalyze");
                    thread.setDaemon(true);
                    return thread;
                },
                (runnable, pool) -> LOGGER.warn("重分析队列已满（容量 {}），本次提交被拒（未花任何模型费用）",
                        QUEUE_CAPACITY));
    }

    @Override
    public boolean submit(Long commentId) {
        if (commentId == null) {
            return false;
        }
        try {
            executor.execute(() -> reanalyze(commentId));
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    /** 后台线程里的一次重分析：<b>同步</b>等 portal 的完整往返，异常一律收敛成日志。 */
    private void reanalyze(Long commentId) {
        long started = System.currentTimeMillis();
        try {
            // portal 的失败用 HTTP 200 + body 里的 code 表达，只有内部凭据被拒才是真 401，因此读 body 的 code。
            CommonResult<Map<String, Object>> result = client.reanalyze(commentId);
            LOGGER.info("评价重分析完成 commentId={} code={} data={} 耗时={}ms",
                    commentId, result == null ? null : result.getCode(),
                    result == null ? null : result.getData(), System.currentTimeMillis() - started);
        } catch (Exception e) {
            LOGGER.error("评价重分析失败 commentId={} 耗时={}ms（列表里的 ai_* 列不会因此变化）",
                    commentId, System.currentTimeMillis() - started, e);
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
    }
}
