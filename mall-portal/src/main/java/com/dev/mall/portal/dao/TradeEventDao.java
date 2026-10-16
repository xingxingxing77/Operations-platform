package com.dev.mall.portal.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 支付域事件台账 {@code ops_trade_event} 的写口（MO-D104-7b）。
 *
 * <p>本批**只有 insert**：读法是 D104-7c 的只读 HTTP 口（{@code GET /internal/ops/trade-events}），
 * ⛔ 不在这里开 SELECT —— 台账的对外形状归内部口，不给 ops_* 账号放权（细化稿 §2 目标 4 + 判据 T6）。
 */
public interface TradeEventDao {

    /**
     * 幂等写：撞 {@code uk_trade_event_idempotency} 时**不改任何列、也不抛**（{@code id = id} 的空更新）。
     *
     * <p>⛔ 不是「失败就吞」——除唯一键之外的错误（列长、非空、表不在）照旧往上抛，
     * 由调用方的事务整体回滚（决策 D5，判据 T2 靠的就是这一条）。
     */
    int insertIdempotent(@Param("eventType") String eventType,
                         @Param("source") String source,
                         @Param("orderId") Long orderId,
                         @Param("orderSn") String orderSn,
                         @Param("schemaVersion") String schemaVersion,
                         @Param("payload") String payload,
                         @Param("idempotencyKey") String idempotencyKey);
}
