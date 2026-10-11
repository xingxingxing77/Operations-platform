package com.dev.mall.portal.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 支付/退款幂等所需的原子 SQL。
 */
public interface PortalPaymentDao {

    /**
     * 幂等闸门：只有把订单从待付款改成已支付的那一次调用返回 1，
     * 重复回调返回 0，调用方必须据此跳过扣库存等只允许一次的副作用
     */
    int markPaidByOrderSn(@Param("orderSn") String orderSn, @Param("payType") Integer payType);

    int markPaidById(@Param("orderId") Long orderId, @Param("payType") Integer payType);

    /**
     * 预生成并绑定本地退款单号。只在 refund_trade_no 仍为空时成功，
     * 因此重复发起会返回 0 行，不会换号重发（支付宝以 out_request_no 做幂等键）
     */
    int bindRefundTrade(@Param("applyId") Long applyId,
                        @Param("refundTradeNo") String refundTradeNo,
                        @Param("refundAmount") java.math.BigDecimal refundAmount);

    int updateRefundStatus(@Param("applyId") Long applyId, @Param("refundStatus") Integer refundStatus);

    /**
     * D95 · **退款成功的幂等闸门**：只有把 {@code refund_status} 从「非 1」改成 1 的那一次返回 1。
     * 调用方据此决定**只允许一次的副作用**（券退还、积分/成长值冲销）要不要跑 ——
     * 与 {@link #markPaidByOrderSn} 同形（"改状态那一次才作数"）。
     */
    int markRefundSuccessOnce(@Param("applyId") Long applyId);

    com.dev.mall.portal.domain.RefundContext selectRefundContext(@Param("applyId") Long applyId);
}
