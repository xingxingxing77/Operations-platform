package com.dev.mall.admin.merchant.order.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

/**
 * 子单发货参数（B-MT4，商家面 M4-03 / 平台代发货共用）。
 */
@Getter
@Setter
public class SubOrderShipParam {
    @Schema(title = "物流公司")
    private String deliveryCompany;
    @Schema(title = "物流单号")
    private String deliverySn;
}
