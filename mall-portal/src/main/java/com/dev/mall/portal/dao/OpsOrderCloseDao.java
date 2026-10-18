package com.dev.mall.portal.dao;

import org.apache.ibatis.annotations.Param;

/**
 * G-1（MO-M12a）：已支付订单**收口**所需的原子 SQL。
 *
 * <p>🔴 本 DAO 只有「把订单状态按目标态改一次」这一件事 —— ⛔ 不碰库存/券/积分
 * （那三件各自是独立动作，见 `plan/2026-10-19-M12a-已支付订单受控收口写口-施工细化稿.md` §2）。
 */
public interface OpsOrderCloseDao {

    /**
     * 收口闸门：只有把订单从 {@code expectStatus} 改成 4（已关闭）的那一次返回 1。
     *
     * <p>与 {@code PortalPaymentDao#markPaidByOrderSn} 同形 —— "改状态那一次才作数"，
     * 并发取消/状态漂移时 0 行，由 Service 读当前态分流（幂等跳过 or 409）。
     */
    int closePaidOrder(@Param("orderId") Long orderId, @Param("expectStatus") Integer expectStatus);

    /** 当前订单状态（CAS 0 行时用来分辨「已是终态（幂等）」与「被别人改了（409）」）。查无返回 null。 */
    Integer selectStatus(@Param("orderId") Long orderId);
}
