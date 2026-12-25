package com.dev.mall.admin.order.dao;

import com.dev.mall.admin.order.dto.OmsOrderDailyTrend;
import com.dev.mall.admin.order.dto.OmsOrderDeliveryParam;
import com.dev.mall.admin.order.dto.OmsOrderDetail;
import com.dev.mall.admin.order.dto.OmsOrderQueryParam;
import com.dev.mall.model.OmsOrder;
import org.apache.ibatis.annotations.Param;

import java.util.Date;
import java.util.List;

/**
 * 订单自定义查询Dao
 */
public interface OmsOrderDao {
    /**
     * 条件查询订单
     */
    List<OmsOrder> getList(@Param("queryParam") OmsOrderQueryParam queryParam);

    /**
     * 批量发货
     */
    int delivery(@Param("list") List<OmsOrderDeliveryParam> deliveryParamList);

    /**
     * 获取订单详情
     */
    OmsOrderDetail getDetail(@Param("id") Long id);

    /**
     * 订单日报：按 create_time 的「日」聚合（窗口 {@code [from, to)}，只算 delete_status=0）。
     * 返回的是有订单的那几天；零订单的日子由 Service 层补 0（见 {@code OmsOrderServiceImpl.dailyTrend}）。
     */
    List<OmsOrderDailyTrend> dailyTrend(@Param("from") Date from, @Param("to") Date to);
}
