package com.dev.mall.service.impl;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.feign.SearchIndexClient;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.service.ProductIndexSyncService;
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
 * 商品写成功后刷单条 ES 文档（批21 乙档；为什么不做成定时全量、为什么不落失败表见 D53）。
 *
 * <p>三件要一起看的设计约束：
 * <ol>
 *   <li><b>只在提交之后动手</b>：mall-admin 的事务代理是在 service 方法<em>返回时</em>才提交
 *       （{@code PmsProductController.java:53}），所以在事务里直接发 Feign 会读到未提交行、
 *       甚至给一次已回滚的写去建索引 ⇒ 挂 afterCommit。</li>
 *   <li><b>该建还是该删由本类判</b>：search 侧的 {@code create(id)} 对下架/软删商品查不出行，
 *       于是返回 {@code data:null} 并把<strong>旧文档留在 ES 里</strong>
 *       （{@code EsProductServiceImpl.java:99-108} + {@code EsProductDao.xml:41} 的
 *       {@code publish_status = 1} 过滤）。不判就等于「后台下架成功、前台还搜得到」。</li>
 *   <li><b>任何失败都不许回到业务线程</b>：重试到上限只写日志与指标。同步是<strong>尽力</strong>的，
 *       业务写才是既成事实 —— 这是乙档与「失败回滚业务」那条线的分界。</li>
 * </ol>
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

    /** 待处理队列上界：单线程 + 200 条，够吸收一次后台批量编辑；再满就丢弃并告警，不阻塞写。 */
    static final int QUEUE_CAPACITY = 200;

    /** 重试 3 次、退避 1s/5s/15s（拍板 #14 ②）⇒ 最坏 4 发 21 秒，都在独立线程上。 */
    private static final long[] DEFAULT_BACKOFF_MS = {1000L, 5000L, 15000L};

    private final SearchIndexClient searchIndexClient;
    private final PmsProductMapper productMapper;
    /** 可为 null：没带 actuator 的服务或纯单测拿不到 MeterRegistry ⇒ 照旧同步，只是不出指标。 */
    private final MeterRegistry meterRegistry;
    private final boolean enabled;
    private final ExecutorService executor;

    /** 包内可改：判据要跑得快，单测把它设成 0。 */
    private volatile long[] retryBackoffMs = DEFAULT_BACKOFF_MS;

    public ProductIndexSyncServiceImpl(SearchIndexClient searchIndexClient,
                                      PmsProductMapper productMapper,
                                      ObjectProvider<MeterRegistry> meterRegistryProvider,
                                      @Value("${mall.search.index-sync.enabled:true}") boolean enabled) {
        this.searchIndexClient = searchIndexClient;
        this.productMapper = productMapper;
        this.enabled = enabled;
        // 🔴 必须优先取 composite：Boot 同时注册 composite 与具体 registry 且都不带 @Primary，
        // getIfAvailable() 在多候选时静默返回 null ⇒ "日志有失败、指标永远查不到"（同 InternalAuthConfig 的实测教训）。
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
                    count(ACTION_DROPPED);
                    LOGGER.error("ES 同步队列已满（容量 {}），本次刷新已丢弃、业务写不受影响 ⇒ 兜底：POST /internal/esProduct/importAll",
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
        runAfterCommit(() -> executor.submit(() -> {
            try {
                syncOne(productId);
            } catch (RuntimeException e) {
                // 兜底护栏：同步这条链路任何时候都不许把异常送回业务线程或干掉执行器线程。
                count(ACTION_INDEX);
                LOGGER.error("ES 同步任务异常退出（业务写不受影响）：productId={}", productId, e);
            }
        }));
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
     * 在事务里就登记 afterCommit 回调，不在事务里就当场提交任务。
     *
     * <p>🔴 判据 2 钉的就是这句：注册时机≠执行时机。事务里若直接跑，回滚的写也会去建索引。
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
     * 刷一个商品：读回<strong>已提交</strong>的那一行 ⇒ 该在 ES 里就重建，不该就删文档。
     *
     * @return 是否同步成功（false = 已告警、已放弃，业务写不回滚）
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
        LOGGER.error("ES 同步放弃（商品 {} 已提交、业务不回滚）：action={}, 已试 {} 次, 最后错误={} "
                + "⇒ 兜底：带内部凭据调 POST /internal/esProduct/importAll，或重放本条 create/delete",
                productId, action, attempts, lastError);
        return false;
    }

    /** 退避等待；被中断则返回 false（停机时不再重试，让 @PreDestroy 收干净）。 */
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

    void setRetryBackoffMs(long[] backoffMs) {
        this.retryBackoffMs = backoffMs == null || backoffMs.length == 0
                ? DEFAULT_BACKOFF_MS : backoffMs.clone();
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                List<Runnable> pending = executor.shutdownNow();
                LOGGER.warn("ES 同步线程池停机时未跑完，丢弃 {} 条待刷任务（兜底靠 importAll）", pending.size());
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
