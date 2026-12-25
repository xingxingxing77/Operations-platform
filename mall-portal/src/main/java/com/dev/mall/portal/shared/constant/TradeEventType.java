package com.dev.mall.portal.shared.constant;

/**
 * 支付域事件表 {@code ops_trade_event.event_type} 的取值集合。
 *
 * <p>数据库列不用 MySQL ENUM，枚举语义放在 Java 侧常量（与 {@code pms_es_sync_fail_log} 的既有约定一致），
 * 值域在代码里有单一来源，写错的类型在编译期就被拦下。
 *
 * <p>三种类型的分工：入账一条（{@link #ORDER_PAID}），回调面两条
 * （{@link #PAY_CALLBACK_RECEIVED} / {@link #PAY_CALLBACK_REJECTED}）。
 * 有了后两条，诊断时才能区分「回调未送达」与「回调到达但被拒」——只记录入账事件发现不了被拒的回调。
 */
public enum TradeEventType {

    /** 订单状态由「待付款」CAS 更新为「已支付」的那一次变更，与状态更新同事务写入事件表（Outbox 模式）。 */
    ORDER_PAID("order.paid"),

    /** 支付通道通知通过验签与逐字段核对、即将入账之前记录的一行。与 {@link #ORDER_PAID} 分开记录，用于证明回调确实到达。 */
    PAY_CALLBACK_RECEIVED("pay.callback.received"),

    /** 支付通道通知被拒（验签失败或逐字段核对不过）。不记录这一类，就无法诊断「回调到达但被拒」的情形。 */
    PAY_CALLBACK_REJECTED("pay.callback.rejected");

    private final String code;

    TradeEventType(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }
}
