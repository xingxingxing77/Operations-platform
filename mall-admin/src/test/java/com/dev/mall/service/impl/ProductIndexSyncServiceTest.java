package com.dev.mall.service.impl;

import com.dev.mall.common.api.CommonResult;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批21 乙档判据 2：商品写成功后「什么时候刷、刷成什么、刷不动怎么办」这三件事的形状。
 *
 * <p>🔴 这里钉的都是外部看不出来的那几条：
 * afterCommit（在事务里直接发 Feign 会给已回滚的写建索引）、
 * 下架走 delete 而不是 create（search 侧 {@code create(id)} 对下架商品返回 {@code data:null}
 * 且把旧文档留在 ES 里 = 「后台下架了、前台还搜得到」）、
 * 以及本仓特有的失败体 {@code HTTP 200 + body code:500} 也算失败（只读 HTTP 码就是恒绿断言）。
 * 真 ES、真 HTTP 那一条在批21 的 E 档端到端判据里（plan/08-任务卡.md 卡·批21 判据 1）。
 */
class ProductIndexSyncServiceTest {

    private final FakeClient client = new FakeClient();
    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);

    // ==================== 判据 2①：注册时机 ≠ 执行时机 ====================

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

    // ==================== 判据 2②：该建还是该删 ====================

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

    // ==================== 判据 2③：刷不动只告警，不回滚业务 ====================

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

    // ==================== 夹具 ====================

    private void givenProduct(long id, int publishStatus, int deleteStatus) {
        PmsProduct product = new PmsProduct();
        product.setId(id);
        product.setPublishStatus(publishStatus);
        product.setDeleteStatus(deleteStatus);
        when(productMapper.selectByPrimaryKey(id)).thenReturn(product);
    }

    private ProductIndexSyncServiceImpl newService(boolean enabled) {
        ProductIndexSyncServiceImpl service = new ProductIndexSyncServiceImpl(
                client, productMapper, registries(client.meter), enabled);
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

    /** 只记实发的调用：走了哪条路由、带的是哪个 id —— 这条判据要断言的就是「实际发出去的是什么」。 */
    private static final class FakeClient implements com.dev.mall.feign.SearchIndexClient {

        final List<String> calls = new CopyOnWriteArrayList<>();
        final CountDownLatch firstCall = new CountDownLatch(1);
        final SimpleMeterRegistry meter = new SimpleMeterRegistry();
        boolean transportThrows;
        boolean alwaysFailWithBodyCode;
        int failuresRemaining;

        boolean awaitAnyCall() throws InterruptedException {
            return firstCall.await(5, TimeUnit.SECONDS) && !calls.isEmpty();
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

        private CommonResult<Object> record(String op, Long id) {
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
}
