package com.dev.mall.portal.ops.dao;

import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * 支付域事件表 {@code ops_trade_event} 的读写接口。
 *
 * <p>读路径只服务 {@code InternalOpsTradeEventController} 这一个只读 HTTP 接口，使用 portal 自己的
 * 应用账号；数据库账号 {@code ops_reader}/{@code ops_writer} 对本表没有任何授权。这个不对称是刻意的
 * 安全设计：不要改成"给 ops 账号放权、由 mall-ai 直连数据库读"，那会破坏这条已实测的权限边界。
 */
public interface TradeEventDao {

    /**
     * 幂等写入：撞上唯一键 {@code uk_trade_event_idempotency} 时不改任何列、也不抛异常
     * （通过 {@code id = id} 的空更新实现）。
     *
     * <p>并非吞掉一切失败：除唯一键冲突之外的错误（列超长、非空约束、表不存在等）照常向上抛出，
     * 由调用方的事务整体回滚。
     */
    int insertIdempotent(@Param("eventType") String eventType,
                         @Param("source") String source,
                         @Param("orderId") Long orderId,
                         @Param("orderSn") String orderSn,
                         @Param("schemaVersion") String schemaVersion,
                         @Param("payload") String payload,
                         @Param("idempotencyKey") String idempotencyKey);

    /**
     * 按订单读事件：{@code order_id} 或 {@code order_sn} 任一命中即可，按 id 倒序取最近 {@code limit} 条。
     *
     * <p><strong>为什么必须带 {@code orderSn} 这一半</strong>：验签失败的回调走
     * {@code recordCallbackRejected} 落库时，订单可能还没（或没能）解析出来，那一行只有
     * {@code order_sn}、{@code order_id} 为 NULL。若只按 {@code order_id} 过滤，这类
     * "回调已到达但被拒"的记录就永远读不到。订单号由调用方从 {@code oms_order} 解析后传入；
     * 本方法不做跨表查询，SQL 中不写子查询。
     */
    List<Map<String, Object>> selectByOrder(@Param("orderId") Long orderId,
                                            @Param("orderSn") String orderSn,
                                            @Param("limit") int limit);
}
