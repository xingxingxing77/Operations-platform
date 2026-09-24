package com.dev.mall.service;

import java.util.List;

/**
 * 商品 → ES 的单条索引同步（批21 乙档）。
 *
 * <p>口径：业务写成功之后<strong>异步</strong>刷那一篇文档；刷失败只告警、不回滚业务，
 * 全量兜底仍是手工 {@code POST /internal/esProduct/importAll}。机制与不做的部分见
 * docs/decisions.md D53 与本批任务卡（plan/08-任务卡.md 卡·批21）。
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
}
