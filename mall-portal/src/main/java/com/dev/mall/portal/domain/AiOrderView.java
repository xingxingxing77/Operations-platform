package com.dev.mall.portal.domain;

import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderItem;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * 智能客服读订单时的最小投影：只保留回答订单问题必需的字段。
 *
 * <p>不直接输出 {@code OmsOrderDetail}，因为它带收货人姓名、电话、详细地址，
 * 而这份数据会进 LLM 的 prompt——给模型的内容要按「够不够回答问题」裁剪，而不是库里有什么就带什么。
 * 回答「我的订单怎么还没到」只需要：单号、状态、下单/发货/收货时间、金额、商品名与件数。
 *
 * <p>状态文案由服务端给出（{@link #statusText(int)}），不让模型自己去猜 0/1/2/3/4 的含义。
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

    /** 从订单与订单行构造最小投影。 */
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

    /** 订单状态文案的唯一来源（取值含义见 {@code OmsPortalOrderController#list} 的 @Parameter 注解）。 */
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
