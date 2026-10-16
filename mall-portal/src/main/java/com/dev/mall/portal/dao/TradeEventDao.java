package com.dev.mall.portal.dao;

import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * 支付域事件台账 {@code ops_trade_event} 的读写口（MO-D104-7b 写 / MO-D104-7c 读）。
 *
 * <p>读只服务 {@code InternalOpsTradeEventController} 那一枚只读 HTTP 口，走的是 **portal 自己的应用账号**；
 * 🔴 {@code ops_reader}/{@code ops_writer} 对本表**零授权**（7b 的 T6 现证），细化稿 §2 目标 4 与 §7 禁做
 * 第三条要的就是这个不对称 ⇒ ⛔ 别改成「给 ops 账号放权、mall-ai 直连库读」，那会松动 M1 那条已实测的安全性质。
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

    /**
     * 按订单读台账：{@code order_id} 或 {@code order_sn} 命中即可，按 id 倒序取最近 {@code limit} 条。
     *
     * <p>🔴 <strong>为什么必须带 {@code orderSn} 这一半</strong>：验签失败的通知走到 {@code recordCallbackRejected}
     * 时订单还没（或没能）解析出来 ⇒ 那一行只有 {@code order_sn}、{@code order_id} 是 NULL。
     * 只按 {@code order_id} 过滤 ⇒ H2「回调到达但被拒」那格永远读空 ⇒ 「转实」是假的（细化稿 §5 T5、判据 R1）。
     * 由调用方从 {@code oms_order} 解析出订单号再传进来（本方法不跨表查，SQL 里 ⛔ 不写子查询）。
     */
    List<Map<String, Object>> selectByOrder(@Param("orderId") Long orderId,
                                            @Param("orderSn") String orderSn,
                                            @Param("limit") int limit);
}
