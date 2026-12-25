package com.dev.mall.portal.order.dto;

import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsSubOrder;

import java.util.List;

/**
 * 包含订单商品信息的订单详情
 */
public class OmsOrderDetail extends OmsOrder {
    private List<OmsOrderItem> orderItemList;
    /** 子单列表（B-MT4 新订单有值；存量订单为空，由前端按平台自营伪子单展示）。 */
    private List<OmsSubOrder> subOrders;

    public List<OmsOrderItem> getOrderItemList() {
        return orderItemList;
    }

    public void setOrderItemList(List<OmsOrderItem> orderItemList) {
        this.orderItemList = orderItemList;
    }

    public List<OmsSubOrder> getSubOrders() {
        return subOrders;
    }

    public void setSubOrders(List<OmsSubOrder> subOrders) {
        this.subOrders = subOrders;
    }
}
