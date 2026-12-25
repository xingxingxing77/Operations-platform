package com.dev.mall.admin.order.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;

/**
 * 退款执行结果（mall-portal 内部接口回给后台的那部分字段）。
 *
 * <p>只取后台要展示与落日志的列，不整体搬 portal 的 RefundContext：
 * 跨模块共享领域对象会让两边互相牵制（portal 加一个内部字段，后台契约就跟着变）。
 */
public class PortalRefundResult {
    @Getter
    @Setter
    @Schema(title = "退货申请ID")
    private Long applyId;

    @Getter
    @Setter
    @Schema(title = "订单号")
    private String orderSn;

    @Getter
    @Setter
    @Schema(title = "本地退款单号", description = "支付宝幂等键，一旦生成就永不更换；后台失败重发要沿用同一枚")
    private String refundTradeNo;

    @Getter
    @Setter
    @Schema(title = "本次退款金额")
    private BigDecimal refundAmount;

    @Getter
    @Setter
    @Schema(title = "退款状态", description = "1->成功，2->失败")
    private Integer refundStatus;
}
