package com.dev.mall.portal.constant;

/**
 * 支付域事件台账 {@code ops_trade_event.event_type} 的值域（MO-D104-7b，决策 D104 第 7 条）。
 *
 * <p>⛔ 库里不用 ENUM（照 {@code pms_es_sync_fail_log} 的既有约定：ENUM 语义放 Java 侧常量），
 * 但值域在代码里有单一来源 ⇒ 写错的类型编译期就拦掉。
 *
 * <p>三枚类型的分工（细化稿 §2 目标 1）：入账一条（{@link #ORDER_PAID}）+ 回调面两条
 * （{@link #PAY_CALLBACK_RECEIVED} / {@link #PAY_CALLBACK_REJECTED}）。后两条合起来才是诊断域
 * 里 H1「回调未送达」与 H2「回调到达但被拒」能区分开的那半 —— 只落入账事件补不了 H2。
 */
public enum TradeEventType {

    /** 订单从「待付款」CAS 到「已支付」那一次 ⇒ 与状态写同事务落账（Outbox 的那一跳）。 */
    ORDER_PAID("order.paid"),

    /** 通道通知验签与逐字段核对**都过**、正要入账之前落的一行。与 {@link #ORDER_PAID} 分开是为了钉「到达」。 */
    PAY_CALLBACK_RECEIVED("pay.callback.received"),

    /** 通道通知被拒（验签失败 / 逐字段核对不过）。⛔ 不写就不可能诊断出 H2。 */
    PAY_CALLBACK_REJECTED("pay.callback.rejected");

    private final String code;

    TradeEventType(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }
}
