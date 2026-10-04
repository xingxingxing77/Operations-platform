package com.dev.mall.dto;

import java.math.BigDecimal;

/**
 * 订单日报的一行（后台首页「交易趋势」折线用）。
 *
 * <p>🔴 口径（本类就是口径的唯一落点，改这里要同步 {@code docs/api/README.md}）：
 * <ul>
 *   <li><b>按 {@code oms_order.create_time}（下单日）分组</b> —— 不是支付日；未支付单也计入「订单数」；</li>
 *   <li><b>只算 {@code delete_status = 0}</b> —— 与后台订单列表（{@code OmsOrderDao.getList}）同口径；</li>
 *   <li>{@code orderAmount} = {@code SUM(pay_amount)} ⇒ <b>未支付单计 0</b>（实付口径，不是下单金额）。</li>
 * </ul>
 */
public class OmsOrderDailyTrend {
    /** 日期，{@code yyyy-MM-dd}（服务端补零后保证连续，前端可直接当横轴） */
    private String date;
    /** 当日订单数（无单的日子由 Service 补 0，不是缺行） */
    private Long orderCount;
    /** 当日实付金额合计（无单的日子补 0，未支付单计 0） */
    private BigDecimal orderAmount;

    public String getDate() {
        return date;
    }

    public void setDate(String date) {
        this.date = date;
    }

    public Long getOrderCount() {
        return orderCount;
    }

    public void setOrderCount(Long orderCount) {
        this.orderCount = orderCount;
    }

    public BigDecimal getOrderAmount() {
        return orderAmount;
    }

    public void setOrderAmount(BigDecimal orderAmount) {
        this.orderAmount = orderAmount;
    }
}
