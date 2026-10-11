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
    /**
     * 退货物流单号（`oms_order_return_apply.company_no`）。
     * 🔴 T-48①：退款前必须非空 —— 它是「货已经在回程上」的唯一系统证据。
     */
    private String companyNo;

    /**
     * D95 第二半（退款同笔冲销）要用的三格：订单的**会员**与**当初入账的**积分/成长值（`oms_order` 三列）。
     * 🔴 不从 `ums_member` 现读 —— 那是"现在有多少"，与"本单当初挣了多少"不是一回事。
     */
    private Long memberId;
    private Integer orderIntegration;
    private Integer orderGrowth;
}
