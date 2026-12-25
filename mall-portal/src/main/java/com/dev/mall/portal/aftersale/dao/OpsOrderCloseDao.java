package com.dev.mall.portal.aftersale.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 关闭已支付订单所需的原子 SQL。
 *
 * <p>本 DAO 只做一件事：把订单状态按期望值一次性改到目标状态；不处理库存、优惠券、积分，
 * 这三类数据的调整各自是独立动作，由对应的写口负责。
 */
public interface OpsOrderCloseDao {

    /**
     * 按期望状态关闭订单：只有把订单从 {@code expectStatus} 改成 4（已关闭）的那一次更新返回 1。
     *
     * <p>与 {@code PortalPaymentDao#markPaidByOrderSn} 采用同一模式："改状态那一次才作数"。
     * 并发取消或状态已漂移时更新 0 行，由 Service 再查当前状态分流（幂等跳过或返回 409）。
     */
    int closePaidOrder(@Param("orderId") Long orderId, @Param("expectStatus") Integer expectStatus);

    /** 查询订单当前状态；状态更新返回 0 行时用它区分「已处于关闭终态（幂等）」与「状态被其他操作改走（409）」。查无返回 null。 */
    Integer selectStatus(@Param("orderId") Long orderId);
}
