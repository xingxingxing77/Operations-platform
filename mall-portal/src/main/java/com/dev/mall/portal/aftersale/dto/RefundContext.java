package com.dev.mall.portal.aftersale.dto;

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
    /** 本次退款中包含的运费（整子单全退时最后一笔成功退款补记；其余为 0）。 */
    private BigDecimal freightRefundAmount;
    private String refundTradeNo;
    private BigDecimal refundAmount;
    private Integer refundStatus;
    private Integer applyStatus;
    private BigDecimal orderPayAmount;
    /**
     * 退货物流单号（`oms_order_return_apply.company_no`）。
     * 退款前必须非空：它是“货已经在回程上”的唯一系统证据。
     */
    private String companyNo;

    /**
     * 退款同笔冲销所需的三格：订单的会员 id，以及当初入账的积分/成长值（`oms_order` 三列）。
     * 不从 `ums_member` 现读：那里是“现在有多少”，与“本单当初挣了多少”不是一回事。
     */
    private Long memberId;
    private Integer orderIntegration;
    private Integer orderGrowth;
    /** 订单抵扣使用的积分（退款按累计比例退回）。 */
    private Integer orderUseIntegration;

    /** B-MT5 子单退款归属与申请粒度；legacy 订单这三项为 null。 */
    private Long subOrderId;
    private Long merchantId;
    private Long orderItemId;
    private Integer returnQuantity;
    private String refundRequestNo;
    /** 平台仲裁结果（{@code oms_order_return_apply.arbitrate_result}）：APPROVE 表示这笔退款由平台仲裁发起。 */
    private String arbitrateResult;
}
