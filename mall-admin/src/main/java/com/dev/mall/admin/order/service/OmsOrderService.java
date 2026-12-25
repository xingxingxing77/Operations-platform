package com.dev.mall.admin.order.service;

import com.dev.mall.admin.order.dto.*;
import com.dev.mall.model.OmsOrder;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 订单管理 Service：后台侧对订单的查询、发货、关闭、删除、恢复可见性与收货/费用/备注维护。
 */
public interface OmsOrderService {
    /**
     * 订单查询
     */
    List<OmsOrder> list(OmsOrderQueryParam queryParam, Integer pageSize, Integer pageNum);

    /**
     * 批量发货
     */
    @Transactional
    int delivery(List<OmsOrderDeliveryParam> deliveryParamList);

    /**
     * 批量关闭订单
     */
    @Transactional
    int close(List<Long> ids, String note);

    /**
     * 批量删除订单
     */
    int delete(List<Long> ids);

    /**
     * 恢复订单可见性（MallOps 动作 {@code restore_order_visibility} 的执行口）：
     * 只把 {@code delete_status} 由 1 改回 0，不动 {@code status}、金额、{@code payment_time}。
     *
     * <p>方向与 {@link #delete} 刻意相反：只允许"进行中（1 待发货 / 2 已发货）"的订单被恢复 ——
     * 已完成(3) / 已关闭(4) 的订单被软删是正常业务态，不该被这个动作碰。
     *
     * @return 受影响行数；0 = 不满足前置（已恢复过 / 不是进行中 / 不存在）
     */
    int restoreVisibility(Long id);

    /**
     * 获取指定订单详情
     */
    OmsOrderDetail detail(Long id);

    /**
     * 修改订单收货人信息
     */
    @Transactional
    int updateReceiverInfo(OmsReceiverInfoParam receiverInfoParam);

    /**
     * 修改订单费用信息
     */
    @Transactional
    int updateMoneyInfo(OmsMoneyInfoParam moneyInfoParam);

    /**
     * 修改订单备注
     */
    @Transactional
    int updateNote(Long id, String note, Integer status);

    /**
     * 订单日报（按日聚合，含零单的日子；{@code days} 1~365，缺省 7）。
     * 聚合规则见 {@link com.dev.mall.admin.order.dto.OmsOrderDailyTrend} 类注释。
     */
    List<OmsOrderDailyTrend> dailyTrend(Integer days);
}
