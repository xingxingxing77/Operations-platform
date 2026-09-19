package com.dev.mall.portal.domain;

import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;

/**
 * 退款发起所需的上下文（退货申请 + 订单实付）
 */
@Getter
@Setter
public class RefundContext {
    private Long applyId;
    private Long orderId;
    private String orderSn;
    private String memberUsername;
    private BigDecimal returnAmount;
    private String refundTradeNo;
    private BigDecimal refundAmount;
    private Integer refundStatus;
    private Integer applyStatus;
    private BigDecimal orderPayAmount;
}
