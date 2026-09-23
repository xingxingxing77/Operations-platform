package com.dev.mall.portal.domain;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

/**
 * 会员填写「退货寄回」物流信息（T-48①）。
 *
 * <p>只在申请单处于 <b>1 退货中</b> 时可填 —— 后台在 `updateStatus(status=1)` 里确认退货并把退货地址给会员，
 * 会员寄回后把快递公司与单号填进来。退款前 `company_no` 必须非空（见 `AlipayRefundServiceImpl.refund`）。
 */
@Getter
@Setter
public class OmsOrderReturnExpressParam {
    @Schema(title = "退货快递公司")
    private String company;
    @Schema(title = "退货物流单号")
    private String companyNo;
}
