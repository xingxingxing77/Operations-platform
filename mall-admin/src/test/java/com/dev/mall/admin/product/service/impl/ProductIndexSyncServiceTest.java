package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.service.impl.ProductIndexSyncServiceImpl;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.product.dao.EsSyncFailLogDao;
import com.dev.mall.admin.product.dto.EsSyncFailRow;
import com.dev.mall.admin.product.dto.EsSyncReplayResult;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProduct;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static com.dev.mall.admin.product.service.impl.ProductIndexSyncServiceImpl.QUEUE_CAPACITY;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商品写库成功后向 ES 同步索引（ProductIndexSyncServiceImpl）的服务级单测，
 * 覆盖三个问题：什么时候刷、刷成什么、刷不动怎么办。
 *
 * <p>这里钉的都是外部看不出来的行为约束：
 * 同步必须挂在事务 afterCommit 之后（事务内直接发 Feign 调用，会给已回滚的写建索引）；
 * 下架/软删商品要走 delete 而不是 create（search 侧 {@code create(id)} 对下架商品返回 {@code data:null}，
 * 旧文档会留在 ES 里，出现「后台下架了、前台还搜得到」）；
 * 以及失败判定必须看响应体：本项目的 Feign 失败体是 {@code HTTP 200 + body code:500}，
 * 只读 HTTP 状态码会把失败漏判成成功。
 * 真实 ES、真实 HTTP 的端到端验证不在本单测范围内（这里用的是内存假客户端）。
 */
class ProductIndexSyncServiceTest {

    private final FakeClient client = new FakeClient();
    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);
    private final FakeFailLogDao failLog = new FakeFailLogDao();

    // ==================== 注册时机 ≠ 执行时机 ====================

    @Test
    @DisplayName("事务里登记 ⇒ 提交前一次都不碰 ES（连 DB 都不读），afterCommit 之后才刷")
    void transactionDefersTheSyncUntilAfterCommit() throws Exception {
        givenProduct(7L, 1, 0);
        ProductIndexSyncServiceImpl service = newService(true);

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.refreshAfterCommit(7L);

            assertThat(client.calls).as("注册阶段不许发任何索引调用").isEmpty();
            verify(productMapper, never()).selectByPrimaryKey(anyLong());
            List<TransactionSynchronization> registered = TransactionSynchronizationManager.getSynchronizations();
            assertThat(registered).as("只登记一条回调").hasSize(1);

            registered.forEach(TransactionSynchronization::afterCommit);

            assertThat(client.awaitAnyCall()).as("提交之后才真正刷").isTrue();
            assertThat(client.calls).containsExactly("reindex:7");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("阳性对照：不在事务里（那几个无 @Transactional 的批量改状态方法）⇒ 当场排队刷")
    void runsImmediatelyWhenNoTransactionIsSynchronized() throws Exception {
        givenProduct(8L, 1, 0);
        ProductIndexSyncServiceImpl service = newService(true);

        service.refreshAfterCommit(8L);

        assertThat(client.awaitAnyCall()).isTrue();
        assertThat(client.calls).containsExactly("reindex:8");
    }

    // ==================== 该建索引还是该删文档 ====================

    @Test
    @DisplayName("已发布未删 ⇒ 重建文档；下架 / 软删 / 行已不存在 ⇒ 三种都走删除，而不是「返回 null 的假同步」")
    void unpublishedProductsLoseTheDocumentInsteadOfBeingReindexed() {
        ProductIndexSyncServiceImpl service = newService(true);

        givenProduct(11L, 1, 0);
        assertThat(service.syncOne(11L)).isTrue();

        givenProduct(12L, 0, 0);   // publish_status=0 下架
        assertThat(service.syncOne(12L)).isTrue();

        givenProduct(13L, 1, 1);   // delete_status=1 软删
        assertThat(service.syncOne(13L)).isTrue();

        when(productMapper.selectByPrimaryKey(14L)).thenReturn(null);   // 行已不在
        assertThat(service.syncOne(14L)).isTrue();

        assertThat(client.calls).containsExactly("reindex:11", "remove:12", "remove:13", "remove:14");
    }

    // ==================== 刷不动只告警重试，不回滚业务 ====================

    @Test
    @DisplayName("本仓失败体 HTTP 200 + body code:500 ⇒ 判成失败，退避重试共 4 发后放弃、返回 false 并记一次失败指标")
    void bodyCodeFailureIsRetriedFourTimesThenGivenUp() {
        client.alwaysFailWithBodyCode = true;
        givenProduct(21L, 1, 0);
        ProductIndexSyncServiceImpl service = newService(true);

        assertThat(service.syncOne(21L)).as("同步失败不许被当成成功").isFalse();
        assertThat(client.calls).as("1 发 + 3 次重试").hasSize(4);
        assertThat(client.failureCount()).as("放弃时打一次失败计数（告警的可机器读那一半）").isEqualTo(1.0);
    }

    @Test
    @DisplayName("Feign 传输层异常（mall-search 没起 / 连不上）⇒ 同样重试后放弃，异常不许冒出业务线程")
    void transportExceptionIsRetriedAndNeverEscapes() {
        client.transportThrows = true;
        givenProduct(22L, 1, 0);
        ProductIndexSyncServiceImpl service = newService(true);

        assertThat(service.syncOne(22L)).isFalse();
        assertThat(client.calls).hasSize(4);
    }

    @Test
    @DisplayName("中途成功就停：前 2 发失败、第 3 发成功 ⇒ 返回 true 且不再多发")
    void stopsRetryingAsSoonAsOneCallSucceeds() {
        client.failuresRemaining = 2;
        givenProduct(23L, 1, 0);
        ProductIndexSyncServiceImpl service = newService(true);

        assertThat(service.syncOne(23L)).isTrue();
        assertThat(client.calls).hasSize(3);
    }

    @Test
    @DisplayName("开关关掉 ⇒ 登记这条路一条调用都不发（降级 = 只写 DB）；手工重放 syncOne 仍然能刷")
    void switchOffSkipsTheRegistrationPath() {
        givenProduct(31L, 1, 0);
        ProductIndexSyncServiceImpl service = newService(false);

        service.refreshAfterCommit(31L);
        assertThat(client.calls).as("关档 = 退回乙档之前的行为").isEmpty();

        assertThat(service.syncOne(31L)).as("开关不拦运维手工重放").isTrue();
        assertThat(client.calls).containsExactly("reindex:31");
    }

    // ==================== 刷不动要留下「ES 欠谁一次刷新」的失败账（pms_es_sync_fail_log） ====================

    @Test
    @DisplayName("重试到上限放弃 ⇒ 落一条 give_up 账（带商品 id、带判过的动作、attempts=4），而不只是一行日志")
    void giveUpWritesAnAuditableRow() {
        client.alwaysFailWithBodyCode = true;
        givenProduct(41L, 1, 0);
        ProductIndexSyncServiceImpl service = newService(true);

        assertThat(service.syncOne(41L)).isFalse();

        assertThat(failLog.entries()).containsExactly("insert:41:give_up:index:4");
        assertThat(failLog.resolved).as("没刷成功不许销任何人的账").isEmpty();
    }

    @Test
    @DisplayName("同一商品反复失败只累加次数、不新增行（先 UPDATE 后 INSERT）；反复重放不会把表撑大")
    void repeatedFailureAccumulatesInsteadOfInsertingAnotherRow() {
        client.alwaysFailWithBodyCode = true;
        givenProduct(42L, 1, 0);
        ProductIndexSyncServiceImpl service = newService(true);

        assertThat(service.syncOne(42L)).isFalse();
        assertThat(service.syncOne(42L)).isFalse();

        assertThat(failLog.entries()).containsExactly("insert:42:give_up:index:4", "bump:42:give_up:index:8");
        assertThat(failLog.pendingSize()).as("两个商品之外的欠账数：同一商品始终一条").isEqualTo(1);
    }

    @Test
    @DisplayName("阳性对照：刷成功 ⇒ 该商品名下 PENDING 一并销账；失败路径（上一条）一条都不销")
    void successClearsTheOutstandingRows() {
        givenProduct(43L, 1, 0);
        ProductIndexSyncServiceImpl service = newService(true);

        failLog.seedPending(43L);
        assertThat(service.syncOne(43L)).isTrue();

        assertThat(failLog.resolved).containsExactly(43L);
        assertThat(failLog.pendingSize()).isZero();
    }

    @Test
    @DisplayName("队列满被丢弃的那条 ⇒ 账上带得上<strong>是哪个商品</strong>（改回 submit() 就只剩一个 FutureTask，取不到 id）")
    void queueFullDropKeepsTheProductId() throws Exception {
        ProductIndexSyncServiceImpl service = newService(true);
        client.gate = new CountDownLatch(1);
        try {
            for (int i = 0; i < QUEUE_PROBES; i++) {
                service.refreshAfterCommit(1000L + i);
            }
            assertThat(client.awaitWorkerTaken()).as("先让那枚独苗线程卡在任务里，队列才塞得满").isTrue();
        } finally {
            client.gate.countDown();
        }

        List<String> dropped = failLog.entries().stream().filter(e -> e.contains(":queue_full:")).toList();
        assertThat(dropped).as("队列容量 200，塞 " + QUEUE_PROBES + " 条必然有丢弃").isNotEmpty();
        for (String entry : dropped) {
            long id = Long.parseLong(entry.split(":")[1]);
            assertThat(id).as("每条丢弃账都要能归到某个商品：" + entry)
                    .isBetween(1000L, 1000L + QUEUE_PROBES - 1);
        }
    }

    @Test
    @DisplayName("停机时队列里没跑完的任务 ⇒ 逐条落 shutdown 账（这条就是批21 代价①「重启会丢」的落点）")
    void shutdownRecordsEveryLeftoverTask() throws Exception {
        ProductIndexSyncServiceImpl service = newService(true);
        service.setAwaitTerminationSeconds(0L);
        client.gate = new CountDownLatch(1);
        try {
            service.refreshAfterCommit(501L);
            assertThat(client.awaitWorkerTaken()).as("501 已在跑，502/503 还得留在队列里").isTrue();
            service.refreshAfterCommit(502L);
            service.refreshAfterCommit(503L);
            service.shutdown();
        } finally {
            client.gate.countDown();
        }

        assertThat(failLog.entriesOfReason("shutdown"))
                .as("恰好是当时没跑完的那两个商品")
                .containsExactly("insert:502:shutdown:null:1", "insert:503:shutdown:null:1");
    }

    @Test
    @DisplayName("失败账本身写不进（表没建 / 库挂了）⇒ 业务线程与同步线程都不许被带倒")
    void brokenFailLedgerNeverBreaksTheBusinessWrite() throws Exception {
        failLog.poison = true;
        client.alwaysFailWithBodyCode = true;
        givenProduct(61L, 1, 0);
        ProductIndexSyncServiceImpl service = newService(true);

        assertThat(service.syncOne(61L)).as("落账炸了也只降级成日志，放弃与否的返回值不变").isFalse();

        client.gate = new CountDownLatch(1);
        try {
            service.refreshAfterCommit(62L);
            assertThat(client.awaitWorkerTaken()).isTrue();
            for (int i = 0; i < QUEUE_PROBES; i++) {
                service.refreshAfterCommit(2000L + i);
            }
        } finally {
            client.gate.countDown();
        }
        assertThat(failLog.writeAttempts).as("确实动过笔，只是写不进（表不存在）").isGreaterThan(0);
    }

    @Test
    @DisplayName("重放 = 把欠账商品重新入队；🔴 开关关掉只关「自动刷」，运维手工重放照旧走得通")
    void replayReEnqueuesPendingProductsEvenWhenTheSwitchIsOff() throws Exception {
        ProductIndexSyncServiceImpl service = newService(false);
        givenProduct(71L, 1, 0);
        givenProduct(72L, 1, 0);
        failLog.pendingToServe = List.of(71L, 72L);

        EsSyncReplayResult result = service.replayPending(50);

        assertThat(result.pendingProducts()).isEqualTo(2);
        assertThat(result.enqueued()).isEqualTo(2);
        assertThat(client.awaitCalls(2)).as("重放是异步的：端点只负责入队").isTrue();
        assertThat(client.calls).containsExactly("reindex:71", "reindex:72");
        assertThat(result.stillPending()).as("读数只报入队那一刻的欠账，销账由刷成功那一刻自己做")
                .isGreaterThanOrEqualTo(0);
    }

    // ==================== 夹具 ====================

    /** 队列容量 200 + 1 枚在跑 ⇒ 塞到这个数必然触发拒绝路径，又不至于让单测慢。 */
    private static final int QUEUE_PROBES = QUEUE_CAPACITY + 5;

    private void givenProduct(long id, int publishStatus, int deleteStatus) {
        PmsProduct product = new PmsProduct();
        product.setId(id);
        product.setPublishStatus(publishStatus);
        product.setDeleteStatus(deleteStatus);
        when(productMapper.selectByPrimaryKey(id)).thenReturn(product);
    }

    private ProductIndexSyncServiceImpl newService(boolean enabled) {
        ProductIndexSyncServiceImpl service = new ProductIndexSyncServiceImpl(
                client, productMapper, failLog, registries(client.meter), enabled);
        service.setRetryBackoffMs(new long[]{0L, 0L, 0L});
        return service;
    }

    private static ObjectProvider<MeterRegistry> registries(MeterRegistry registry) {
        return new ObjectProvider<>() {
            @Override
            public MeterRegistry getObject() {
                throw new IllegalStateException("本单测不走 getObject()");
            }

            @Override
            public MeterRegistry getObject(Object... args) {
                return registry;
            }

            @Override
            public MeterRegistry getIfAvailable() {
                return registry;
            }

            @Override
            public MeterRegistry getIfUnique() {
                return registry;
            }

            @Override
            public Stream<MeterRegistry> orderedStream() {
                return Stream.of(registry);
            }
        };
    }

    /** 只记录实际发出的调用：走了哪条路由、带的是哪个 id —— 测试要断言的就是「实际发出去的是什么」。 */
    private static final class FakeClient implements com.dev.mall.admin.shared.client.SearchIndexClient {

        final List<String> calls = new CopyOnWriteArrayList<>();
        final CountDownLatch firstCall = new CountDownLatch(1);
        final SimpleMeterRegistry meter = new SimpleMeterRegistry();
        boolean transportThrows;
        boolean alwaysFailWithBodyCode;
        int failuresRemaining;
        /** 设了就代表「卡在发送前」：用来把唯一的工作线程占住，好把待处理队列塞满。 */
        volatile CountDownLatch gate;
        /** gate 生效时，任务一被线程取走就 countDown ⇒ 测试据此判断"工作线程已占住"（不能等 calls，那要等 gate 放开）。 */
        final CountDownLatch workerTaken = new CountDownLatch(1);

        boolean awaitAnyCall() throws InterruptedException {
            return firstCall.await(5, TimeUnit.SECONDS) && !calls.isEmpty();
        }

        boolean awaitWorkerTaken() throws InterruptedException {
            return workerTaken.await(5, TimeUnit.SECONDS);
        }

        boolean awaitCalls(int n) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                if (calls.size() >= n) {
                    return true;
                }
                Thread.sleep(5L);
            }
            return calls.size() >= n;
        }

        double failureCount() {
            return meter.get(ProductIndexSyncServiceImpl.METRIC_FAILED)
                    .tag(ProductIndexSyncServiceImpl.TAG_ACTION, ProductIndexSyncServiceImpl.ACTION_INDEX).counter().count();
        }

        @Override
        public CommonResult<Object> reindex(Long id) {
            return record("reindex", id);
        }

        @Override
        public CommonResult<Object> remove(Long id) {
            return record("remove", id);
        }

        /** 只读对账接口：本类不测它（由 OpsRepairGatewayIT 覆盖），回空即可。 */
        @Override
        public CommonResult<java.util.List<Long>> existingDocIds(java.util.List<Long> ids) {
            return CommonResult.success(java.util.List.of());
        }

        private CommonResult<Object> record(String op, Long id) {
            CountDownLatch block = gate;
            if (block != null) {
                workerTaken.countDown();
                try {
                    block.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            calls.add(op + ":" + id);
            firstCall.countDown();
            if (transportThrows) {
                throw new RuntimeException("模拟 Feign 传输层失败：connection refused");
            }
            if (alwaysFailWithBodyCode) {
                return CommonResult.failed("模拟 search 侧失败体");
            }
            if (failuresRemaining > 0) {
                failuresRemaining--;
                return CommonResult.failed("模拟前几发失败");
            }
            return CommonResult.success(null);
        }
    }

    /**
     * 失败账（pms_es_sync_fail_log）的内存替身。<strong>故意做成有状态的</strong>：「已有欠账时先 UPDATE
     * 累加次数、不再 INSERT」的语义只有让 {@code bumpPending} 真返回影响行数才测得出来 ——
     * 返回常量的假对象会让"反复失败不新增行"这条断言恒真。
     */
    private static final class FakeFailLogDao implements EsSyncFailLogDao {

        final List<String> ledger = new CopyOnWriteArrayList<>();
        final List<Long> resolved = new CopyOnWriteArrayList<>();
        final List<Long> pendingIds = new CopyOnWriteArrayList<>();
        /** 重放取哪几个商品由测试指定（真库里这来自 {@code SELECT ... GROUP BY product_id}）。 */
        List<Long> pendingToServe = List.of();
        boolean poison;
        /** 三个写方法（bump / insert / resolve）各计一次 ⇒ "确实动过笔"，与"写没写进去"是两件事。 */
        int writeAttempts;

        List<String> entries() {
            return List.copyOf(ledger);
        }

        List<String> entriesOfReason(String reason) {
            return ledger.stream().filter(e -> e.contains(":" + reason + ":")).toList();
        }

        int pendingSize() {
            return pendingIds.size();
        }

        void seedPending(long productId) {
            pendingIds.add(productId);
        }

        private void check() {
            writeAttempts++;
            if (poison) {
                throw new RuntimeException("模拟失败账写不进去：Table 'mall.pms_es_sync_fail_log' doesn't exist");
            }
        }

        @Override
        public int bumpPending(Long productId, String failReason, String attemptedAction, String lastError, int attempts) {
            check();
            if (!pendingIds.contains(productId)) {
                return 0;
            }
            int total = totalAttemptsOf(productId) + attempts;
            ledger.add("bump:" + productId + ":" + failReason + ":" + attemptedAction + ":" + total);
            return 1;
        }

        @Override
        public int insertFailure(Long productId, String failReason, String attemptedAction, String lastError, int attempts) {
            check();
            pendingIds.add(productId);
            ledger.add("insert:" + productId + ":" + failReason + ":" + attemptedAction + ":" + attempts);
            return 1;
        }

        @Override
        public int resolveByProduct(Long productId) {
            check();
            int removed = 0;
            while (pendingIds.remove(productId)) {
                removed++;
            }
            if (removed > 0) {
                resolved.add(productId);
            }
            return removed;
        }

        @Override
        public List<Long> selectPendingProductIds(int limit) {
            return pendingToServe.stream().limit(limit).toList();
        }

        @Override
        public List<EsSyncFailRow> selectRecent(String status, int limit) {
            return List.of();
        }

        @Override
        public int countByStatus(String status) {
            return "PENDING".equals(status) ? pendingIds.size() : 0;
        }

        private int totalAttemptsOf(Long productId) {
            for (int i = ledger.size() - 1; i >= 0; i--) {
                String[] parts = ledger.get(i).split(":");
                if (parts[1].equals(String.valueOf(productId))) {
                    return Integer.parseInt(parts[parts.length - 1]);
                }
            }
            return 0;
        }
    }
}
