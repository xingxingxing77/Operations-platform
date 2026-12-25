package com.dev.mall.portal.payment.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 支付/退款幂等所需的原子 SQL。
 */
public interface PortalPaymentDao {

    /**
     * 支付成功的幂等控制：只有把订单从「待付款」改成「已支付」的那一次调用返回 1，
     * 重复回调返回 0；调用方必须据此跳过扣库存等只允许执行一次的副作用
     */
    int markPaidByOrderSn(@Param("orderSn") String orderSn, @Param("payType") Integer payType);

    /** 同 {@link #markPaidByOrderSn} 的幂等控制，按订单主键定位待付款订单。 */
    int markPaidById(@Param("orderId") Long orderId, @Param("payType") Integer payType);

    /**
     * 预生成并绑定本地退款单号。只在 refund_trade_no 仍为空时成功，
     * 因此重复发起会返回 0 行，不会换号重发（支付宝以 out_request_no 做幂等键）
     */
    int bindRefundTrade(@Param("applyId") Long applyId,
                        @Param("refundTradeNo") String refundTradeNo,
                        @Param("refundAmount") java.math.BigDecimal refundAmount);

    /** 直接写入退款申请状态，不带幂等条件；幂等语义由 {@link #markRefundSuccessOnce} 承担。 */
    int updateRefundStatus(@Param("applyId") Long applyId, @Param("refundStatus") Integer refundStatus);

    /**
     * 退款成功的幂等控制：只有把 {@code refund_status} 从「非 1」改成 1 的那一次调用返回 1。
     * 调用方据此决定券退还、积分/成长值冲销这类只允许执行一次的副作用要不要执行，
     * 与 {@link #markPaidByOrderSn} 同一约定：改状态成功的那一次才作数。
     */
    int markRefundSuccessOnce(@Param("applyId") Long applyId);

    /** 按退款申请 ID 读取处理退款所需的上下文（申请单与对应订单的支付信息）。 */
    com.dev.mall.portal.aftersale.dto.RefundContext selectRefundContext(@Param("applyId") Long applyId);

}
