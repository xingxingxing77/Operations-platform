package com.dev.mall.portal.aftersale.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

/**
 * 会员填写的「退货寄回」物流信息。
 *
 * <p>只在售后申请单处于 <b>1 退货中</b> 状态时可填：后台通过 {@code updateStatus(status=1)}
 * 确认退货并把退货地址提供给会员，会员寄回后把快递公司与单号填进来。
 * 发起退款前 {@code company_no} 必须非空（见 {@code AlipayRefundServiceImpl.refund}）。
 */
@Getter
@Setter
public class OmsOrderReturnExpressParam {
    @Schema(title = "退货快递公司")
    private String company;
    @Schema(title = "退货物流单号")
    private String companyNo;
}
