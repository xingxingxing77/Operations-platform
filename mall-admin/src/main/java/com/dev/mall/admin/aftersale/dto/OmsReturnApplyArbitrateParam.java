package com.dev.mall.admin.aftersale.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

/** 平台仲裁参数（A5-02）：approve=true 支持会员并触发退款；false 维持商家拒绝。 */
@Getter
@Setter
public class OmsReturnApplyArbitrateParam {
    @Schema(title = "是否支持会员申诉（true=通过并触发退款，false=维持拒绝）")
    private Boolean approve;
    @Schema(title = "仲裁备注")
    private String note;
}
