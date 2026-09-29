package com.dev.mall.portal.domain;

import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderItem;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * A3 智能客服取订单时的**最小投影**。
 *
 * <p>🔴 为什么不用现成的 {@code OmsOrderDetail} 直接出：它包含**收货人姓名、电话、详细地址**。
 * 这份数据会进 LLM 的 prompt ⇒ 出站给模型的内容要按"够不够回答问题"来裁剪，而不是"库里有什么就带什么"。
 * 客服要回答「我的订单怎么还没到」只需要：单号、状态、下单/发货/收货时间、金额、商品名与件数。
 *
 * <p>⚠️ 状态文案在这里由**服务端**给出（{@link #statusText(int)}）—— 让模型自己去猜 0/1/2/3/4 是什么意思，
 * 就是让它"凭常识答"，与 A3 那条红线相反。
 */
public class AiOrderView {

    private String orderSn;
    private Integer status;
    private String statusText;
    private BigDecimal payAmount;
    private Date createTime;
    private Date deliveryTime;
    private Date receiveTime;
    private List<String> items;

    public static AiOrderView of(OmsOrder order, List<OmsOrderItem> items) {
        AiOrderView view = new AiOrderView();
        view.orderSn = order.getOrderSn();
        view.status = order.getStatus();
        view.statusText = statusText(order.getStatus() == null ? -1 : order.getStatus());
        view.payAmount = order.getPayAmount();
        view.createTime = order.getCreateTime();
        view.deliveryTime = order.getDeliveryTime();
        view.receiveTime = order.getReceiveTime();
        List<String> names = new ArrayList<>();
        if (items != null) {
            for (OmsOrderItem item : items) {
                names.add(item.getProductName() + " x" + item.getProductQuantity());
            }
        }
        view.items = names;
        return view;
    }

    /** 订单状态文案的唯一来源（取值面见 `OmsPortalOrderController#list` 的 @Parameter 注解）。 */
    static String statusText(int status) {
        switch (status) {
            case 0: return "待付款";
            case 1: return "待发货";
            case 2: return "已发货";
            case 3: return "已完成";
            case 4: return "已关闭";
            default: return "未知";
        }
    }

    public String getOrderSn() { return orderSn; }
    public Integer getStatus() { return status; }
    public String getStatusText() { return statusText; }
    public BigDecimal getPayAmount() { return payAmount; }
    public Date getCreateTime() { return createTime; }
    public Date getDeliveryTime() { return deliveryTime; }
    public Date getReceiveTime() { return receiveTime; }
    public List<String> getItems() { return items; }
}
