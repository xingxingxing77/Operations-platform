package com.dev.mall.admin.product.service.impl;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.admin.product.dao.EsSyncFailLogDao;
import com.dev.mall.admin.product.dto.EsSyncFailRow;
import com.dev.mall.admin.product.dto.EsSyncReplayResult;
import com.dev.mall.admin.shared.client.SearchIndexClient;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.admin.product.service.ProductIndexSyncService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 商品写库成功后异步刷新对应的单条 ES 文档（不是定时全量重建）。
 *
 * <p>三条设计约束：
 * <ol>
 *   <li><b>只在事务提交之后动手</b>：mall-admin 的事务在 service 方法<em>返回时</em>才提交
 *       （见 {@code PmsProductController.java:53}），在事务里直接发 Feign 会读到未提交行，
 *       甚至给一次已回滚的写去建索引，因此回调挂在 afterCommit 上。</li>
 *   <li><b>该建还是该删由本类判断</b>：search 侧的 {@code create(id)} 对下架/软删商品查不出行，
 *       只会返回 {@code data:null} 并把<strong>旧文档留在 ES 里</strong>
 *       （见 {@code EsProductServiceImpl.java:99-108} 与 {@code EsProductDao.xml:41} 的
 *       {@code publish_status = 1} 过滤）。不判断就等于"后台下架成功、前台还搜得到"。</li>
 *   <li><b>任何失败都不许抛回业务线程</b>：重试到上限后只写日志与指标。ES 同步是<strong>尽力而为</strong>的，
 *       业务写才是既成事实，不因同步失败而回滚。</li>
 * </ol>
 *
 * <p>"尽力而为"同时要求<strong>可追溯</strong>：四个失败出口（重试放弃 / 队列满 / 任务抛异常 /
 * 停机残留）各写一行 {@code pms_es_sync_fail_log}，任一商品刷新成功就把它名下 PENDING 记录结清，
 * 让"ES 还欠谁一次刷新"成为可对账的数据，而不是只能翻日志的告警。
 * 写失败记录本身也包在 try/catch 里：<strong>失败记录不可用时不允许拖垮商品编辑主链路</strong>。
 */
@Service
public class ProductIndexSyncServiceImpl implements ProductIndexSyncService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProductIndexSyncServiceImpl.class);

    /** 失败计数指标名；tag 只有 action，基数有上界（商品 id 留在日志里供关键字告警，不进 tag）。 */
    static final String METRIC_FAILED = "product.index.sync.fail";
    static final String TAG_ACTION = "action";
    static final String ACTION_INDEX = "index";
    static final String ACTION_REMOVE = "remove";
    static final String ACTION_DROPPED = "dropped";

    /** 失败记录的四种成因（写入 {@code pms_es_sync_fail_log.fail_reason}，不用 ENUM）。 */
    static final String REASON_GIVE_UP = "give_up";
    static final String REASON_QUEUE_FULL = "queue_full";
    static final String REASON_TASK_ERROR = "task_error";
    static final String REASON_SHUTDOWN = "shutdown";
    static final String STATUS_PENDING = "PENDING";

    /** 待处理队列上界：单线程 + 200 条，够吸收一次后台批量编辑；再满就丢弃并写失败记录，不阻塞写。 */
    static final int QUEUE_CAPACITY = 200;

    /** 重放一次最多带多少个商品（端点没传 limit 时的默认）：防一次误操作把 200 的队列全占了。 */
    static final int DEFAULT_REPLAY_LIMIT = 50;

    /** 重试 3 次、退避 1s/5s/15s，最坏 4 次尝试共 21 秒，都在独立线程上进行。 */
    private static final long[] DEFAULT_BACKOFF_MS = {1000L, 5000L, 15000L};

    private final SearchIndexClient searchIndexClient;
    private final PmsProductMapper productMapper;
    /** 构造期注入：Spring 会先销毁本 bean 再销毁依赖的 mapper，因此 {@code @PreDestroy} 停机时还能把残留任务写入失败表。 */
    private final EsSyncFailLogDao failLogDao;
    /** 可为 null：没带 actuator 的服务或纯单测拿不到 MeterRegistry，此时照常同步，只是不出指标。 */
    private final MeterRegistry meterRegistry;
    private final boolean enabled;
    private final ExecutorService executor;

    /** 包内可改：单测把它设成 0，跳过退避等待以便立即断言。 */
    private volatile long[] retryBackoffMs = DEFAULT_BACKOFF_MS;

    /** 同上：停机时给待刷任务留多少秒收尾。生产是 5 秒，单测设 0 才能立即拿到没跑完的那批任务。 */
    private volatile long awaitTerminationSeconds = 5L;

    public ProductIndexSyncServiceImpl(SearchIndexClient searchIndexClient,
                                      PmsProductMapper productMapper,
                                      EsSyncFailLogDao failLogDao,
                                      ObjectProvider<MeterRegistry> meterRegistryProvider,
                                      @Value("${mall.search.index-sync.enabled:true}") boolean enabled) {
        this.searchIndexClient = searchIndexClient;
        this.productMapper = productMapper;
        this.failLogDao = failLogDao;
        this.enabled = enabled;
        // 必须优先取 composite：Boot 会同时注册 composite 与具体 registry 且都不带 @Primary，
        // getIfAvailable() 在多候选时静默返回 null，症状是"日志有失败、指标永远查不到"（与 InternalAuthConfig 相同的坑）。
        this.meterRegistry = meterRegistryProvider.orderedStream()
                .filter(CompositeMeterRegistry.class::isInstance)
                .findFirst()
                .orElseGet(meterRegistryProvider::getIfAvailable);
        this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                runnable -> {
                    Thread thread = new Thread(runnable, "es-index-sync");
                    thread.setDaemon(true);
                    return thread;
                },
                (runnable, pool) -> {
                    // 被丢的这一条要写入失败表，否则事后没人知道丢了哪个商品。
                    //    取不到 productId 只可能是塞进池子的不是 IndexTask，那正是 submit() 要规避的包装陷阱（见 refreshAfterCommit）。
                    count(ACTION_DROPPED);
                    Long dropped = runnable instanceof IndexTask task ? task.productId : null;
                    if (dropped != null) {
                        recordFailure(dropped, REASON_QUEUE_FULL, null,
                                "待处理队列已满（容量 " + QUEUE_CAPACITY + "），刷新被丢弃");
                    }
                    LOGGER.error("ES 同步队列已满（容量 {}），本次刷新已丢弃、业务写不受影响 ⇒ 已落失败账，"
                                    + "可查 GET /internal/product/index-sync/failures，或 POST .../replay 重放；全量兜底仍是 importAll",
                            QUEUE_CAPACITY);
                });
    }

    @Override
    public void refreshAfterCommit(Long productId) {
        if (productId == null) {
            return;
        }
        if (!enabled) {
            LOGGER.debug("ES 单条同步已被开关关闭（mall.search.index-sync.enabled=false），跳过 productId={}", productId);
            return;
        }
        runAfterCommit(() -> submit(new IndexTask(productId)));
    }

    /**
     * 必须用 {@code execute} 而不是 {@code submit}：{@code submit} 会把 Runnable 包成 FutureTask 再交给池，
     * 于是队列满时的拒绝回调拿到的是 FutureTask，<strong>读不到是哪个商品被丢</strong>，失败记录只能写成"丢了 1 条"。
     * 本类不取 Future（异步、且异常已在任务内吞掉），换 execute 没有任何损失。
     */
    private void submit(IndexTask task) {
        executor.execute(task);
    }

    @Override
    public List<EsSyncFailRow> listFailures(String status, int limit) {
        return failLogDao.selectRecent(status, limit);
    }

    /**
     * 重放 = 把还欠着的商品<strong>重新入队</strong>，不在本请求线程里逐条等（最坏 4 次尝试 21 秒 × N 会把端点拖到分钟级）。
     * 刷新成功的那条由 {@link #syncOne} 自己结清记录，端点只报"入队了多少、当前还欠多少"，随后复查 failures 即为最终结果。
     */
    @Override
    public EsSyncReplayResult replayPending(int limit) {
        int capped = limit <= 0 ? DEFAULT_REPLAY_LIMIT : Math.min(limit, QUEUE_CAPACITY);
        List<Long> pending = failLogDao.selectPendingProductIds(capped);
        int enqueued = 0;
        for (Long productId : pending) {
            try {
                submit(new IndexTask(productId));
                enqueued++;
            } catch (RuntimeException e) {
                // 队列满会被拒绝处理器处理并记 queue_full；走到这里的是别的意外，该商品的记录仍是 PENDING。
                LOGGER.error("ES 失败账重放入队失败：productId={} 仍记为 PENDING", productId, e);
            }
        }
        int stillPending = failLogDao.countByStatus(STATUS_PENDING);
        LOGGER.warn("ES 失败账重放：取到 {} 个欠账商品、入队 {} 个，当前仍欠 {} 条 ⇒ 稍后用 GET /internal/product/index-sync/failures 复查",
                pending.size(), enqueued, stillPending);
        return new EsSyncReplayResult(pending.size(), enqueued, stillPending);
    }

    @Override
    public void refreshAfterCommit(List<Long> productIds) {
        if (productIds == null) {
            return;
        }
        for (Long id : productIds) {
            refreshAfterCommit(id);
        }
    }

    /**
     * 在事务里就登记 afterCommit 回调，不在事务里就当场执行任务。
     *
     * <p>注册时机不等于执行时机：事务里若直接执行，已回滚的写也会去建索引。
     */
    static void runAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    /**
     * 刷新一个商品：读回<strong>已提交</strong>的那一行，该在 ES 里就重建，不该在就删文档。
     *
     * @return 是否同步成功（false = 已告警并放弃重试，业务写不回滚）
     */
    boolean syncOne(Long productId) {
        PmsProduct product = productMapper.selectByPrimaryKey(productId);
        boolean shouldBeIndexed = product != null
                && !Integer.valueOf(1).equals(product.getDeleteStatus())
                && Integer.valueOf(1).equals(product.getPublishStatus());
        String action = shouldBeIndexed ? ACTION_INDEX : ACTION_REMOVE;
        int attempts = retryBackoffMs.length + 1;
        String lastError = null;

        for (int attempt = 1; attempt <= attempts; attempt++) {
            if (attempt > 1) {
                if (!waitBefore(attempt, retryBackoffMs[attempt - 2])) {
                    break;
                }
            }
            try {
                CommonResult<Object> result = shouldBeIndexed
                        ? searchIndexClient.reindex(productId)
                        : searchIndexClient.remove(productId);
                if (result != null && result.getCode() == ResultCode.SUCCESS.getCode()) {
                    if (attempt > 1) {
                        LOGGER.warn("ES 同步第 {} 次尝试成功：productId={}, action={}", attempt, productId, action);
                    }
                    // 结清：这一篇文档现在是新的，该商品名下所有待刷记录一并销掉（哪怕记录是别的写路径留下的）。
                    resolveQuietly(productId);
                    return true;
                }
                lastError = result == null ? "空响应"
                        : "HTTP 200 + body code=" + result.getCode() + " " + result.getMessage();
            } catch (Exception e) {
                lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            LOGGER.warn("ES 同步第 {}/{} 次失败：productId={}, action={}, 原因={}",
                    attempt, attempts, productId, action, lastError);
        }

        count(action);
        recordFailure(productId, REASON_GIVE_UP, action, lastError);
        LOGGER.error("ES 同步放弃（商品 {} 已提交、业务不回滚）：action={}, 已试 {} 次, 最后错误={} "
                + "⇒ 已落失败账：POST /internal/product/index-sync/replay 重放本条，或带内部凭据调 POST /internal/esProduct/importAll",
                productId, action, attempts, lastError);
        return false;
    }

    /** 退避等待；被中断则返回 false（停机时不再重试，让 @PreDestroy 收尾干净）。 */
    private boolean waitBefore(int attempt, long millis) {
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.warn("ES 同步退避被中断，停止重试：attempt={}", attempt);
            return false;
        }
    }

    private void count(String action) {
        if (meterRegistry != null) {
            meterRegistry.counter(METRIC_FAILED, TAG_ACTION, action).increment();
        }
    }

    /**
     * 记一条失败记录。<strong>先 UPDATE 再 INSERT</strong>：同一商品反复失败只累加 {@code attempts}，
     * 不会每重放一次多一行（表不被撑大，待办也一直指向同一个问题）。
     *
     * <p>整段包在 try/catch 里，而且这是本类唯一一处<strong>可能被业务线程执行</strong>的 DB 写
     * （队列满的拒绝回调就跑在调 {@code refreshAfterCommit} 的那个线程上），因此失败表写不进去时
     * 只允许降级成一行日志，绝不许把商品编辑拖垮。
     */
    void recordFailure(Long productId, String reason, String attemptedAction, String lastError) {
        if (productId == null) {
            return;
        }
        try {
            String error = truncate(lastError);
            int attempts = REASON_GIVE_UP.equals(reason) ? retryBackoffMs.length + 1 : 1;
            if (failLogDao.bumpPending(productId, reason, attemptedAction, error, attempts) == 0) {
                failLogDao.insertFailure(productId, reason, attemptedAction, error, attempts);
            }
        } catch (RuntimeException e) {
            LOGGER.error("写 ES 同步失败账时又坏了（业务写不受影响）：productId={}, reason={}", productId, reason, e);
        }
    }

    /** 刷新成功后把该商品的待刷记录全部结清。同上，异常一律就地吞掉。 */
    void resolveQuietly(Long productId) {
        try {
            int resolved = failLogDao.resolveByProduct(productId);
            if (resolved > 0) {
                LOGGER.warn("ES 同步成功并销账：productId={}, 结清 {} 条欠账", productId, resolved);
            }
        } catch (RuntimeException e) {
            LOGGER.error("ES 同步已成功但销账失败（下次对账会多看到一条 PENDING）：productId={}", productId, e);
        }
    }

    /** {@code last_error} 列宽 512；Feign 的异常链可能远超，超长会导致整条 INSERT 失败，因此写入前先截断。 */
    private static String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() <= 512 ? text : text.substring(0, 509) + "...";
    }

    /**
     * 一个待刷任务。<strong>必须是池认识的普通 Runnable</strong>：拒绝回调与停机残留都靠把它认出来才能说出"丢的是哪个商品"，
     * 这就是 {@link #submit} 用 execute 而不用 submit 的原因。
     */
    private final class IndexTask implements Runnable {
        private final long productId;

        IndexTask(long productId) {
            this.productId = productId;
        }

        @Override
        public void run() {
            try {
                syncOne(productId);
            } catch (RuntimeException e) {
                // 兜底护栏：同步这条链路任何时候都不许把异常送回业务线程或干掉执行器线程。
                count(ACTION_INDEX);
                recordFailure(productId, REASON_TASK_ERROR, null, e.getClass().getSimpleName() + ": " + e.getMessage());
                LOGGER.error("ES 同步任务异常退出（业务写不受影响）：productId={}", productId, e);
            }
        }
    }

    void setRetryBackoffMs(long[] backoffMs) {
        this.retryBackoffMs = backoffMs == null || backoffMs.length == 0
                ? DEFAULT_BACKOFF_MS : backoffMs.clone();
    }

    void setAwaitTerminationSeconds(long seconds) {
        this.awaitTerminationSeconds = seconds;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(awaitTerminationSeconds, TimeUnit.SECONDS)) {
                List<Runnable> pending = executor.shutdownNow();
                // 进程重启时队列里没跑完的刷新会丢，且没有失败表可补——因此逐条写入失败记录，重启后用 replay 补回。
                for (Runnable runnable : pending) {
                    if (runnable instanceof IndexTask task) {
                        recordFailure(task.productId, REASON_SHUTDOWN, null, "停机时队列里未跑完的待刷任务");
                    }
                }
                LOGGER.warn("ES 同步线程池停机时未跑完，{} 条待刷任务已落失败账（重启后调 POST /internal/product/index-sync/replay 补）",
                        pending.size());
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
