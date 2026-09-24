package com.dev.mall.service;

import com.dev.mall.dto.EsSyncFailRow;
import com.dev.mall.dto.EsSyncReplayResult;

import java.util.List;

/**
 * 商品 → ES 的单条索引同步（批21 乙档）。
 *
 * <p>口径：业务写成功之后<strong>异步</strong>刷那一篇文档；刷失败只告警、不回滚业务，
 * 全量兜底仍是手工 {@code POST /internal/esProduct/importAll}。机制与不做的部分见
 * docs/decisions.md D53 与本批任务卡（plan/08-任务卡.md 卡·批21）。
 *
 * <p>批24 起补上"可追溯"那一半：刷不动的商品会记进 {@code pms_es_sync_fail_log}，
 * 由 {@link #listFailures} 读出、{@link #replayPending} 重放（D54）。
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
     * 读失败账。
     *
     * @param status {@code PENDING} / {@code RESOLVED}，传 null 表示不限状态
     */
    List<EsSyncFailRow> listFailures(String status, int limit);

    /**
     * 把还欠着的商品重新入队（<strong>异步</strong>，本方法不等结果）。
     *
     * <p>销账由刷成功那一刻自己做 ⇒ 返回值只说明"入队了多少、当前还欠多少"，终态要靠 {@link #listFailures} 复查。
     * 与开关无关：{@code mall.search.index-sync.enabled=false} 只是不自动刷，运维手工重放照旧能走。
     */
    EsSyncReplayResult replayPending(int limit);
}
