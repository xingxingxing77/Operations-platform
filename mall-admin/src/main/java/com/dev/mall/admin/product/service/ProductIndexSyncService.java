package com.dev.mall.admin.product.service;

import com.dev.mall.admin.product.dto.EsSyncFailRow;
import com.dev.mall.admin.product.dto.EsSyncReplayResult;

import java.util.List;

/**
 * 商品 → ES 的单条索引同步。
 *
 * <p>约定：业务写库成功之后<strong>异步</strong>刷新对应的 ES 文档；刷新失败只告警、不回滚业务，
 * 全量兜底是手工调用 {@code POST /internal/esProduct/importAll} 重新导入。
 *
 * <p>失败可追溯：刷新一直不成功的商品会记入 {@code pms_es_sync_fail_log} 表，
 * 通过 {@link #listFailures} 查询、{@link #replayPending} 重新入队重刷。
 */
public interface ProductIndexSyncService {

    /**
     * 登记「本商品写完之后刷一次 ES」。
     *
     * <p>调用点可以在事务里：注册的是 afterCommit 回调，回滚就不会触发；
     * 不在事务里（如那几个没有 {@code @Transactional} 的批量改状态方法）则当场排队执行。
     * 本方法不抛异常也不阻塞调用线程 —— 真正的调用在独立线程上。
     */
    void refreshAfterCommit(Long productId);

    /** 批量版：ids 逐个登记，空列表与 null 直接返回。 */
    void refreshAfterCommit(List<Long> productIds);

    /**
     * 查询刷新失败的记录。
     *
     * @param status {@code PENDING} / {@code RESOLVED}，传 null 表示不限状态
     */
    List<EsSyncFailRow> listFailures(String status, int limit);

    /**
     * 把尚未刷新成功的商品重新入队（<strong>异步</strong>，本方法不等结果）。
     *
     * <p>失败记录只有在刷新成功那一刻才会被标记为已解决，所以返回值只说明"入队了多少、当前还积压多少"，
     * 最终状态要靠 {@link #listFailures} 复查。不受 {@code mall.search.index-sync.enabled} 开关影响：
     * 开关为 {@code false} 时只是不自动刷新，运维手工重放仍然可用。
     */
    EsSyncReplayResult replayPending(int limit);
}
