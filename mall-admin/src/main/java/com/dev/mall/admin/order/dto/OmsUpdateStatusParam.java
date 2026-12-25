package com.dev.mall.admin.order.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;

/**
 * 确认收货提交参数
 */
@Getter
@Setter
public class OmsUpdateStatusParam {
    @Schema(title = "服务单号")
    private Long id;
    @Schema(title = "收货地址关联id")
    private Long companyAddressId;
    @Schema(title = "确认退款金额")
    private BigDecimal returnAmount;
    @Schema(title = "处理备注")
    private String handleNote;
    @Schema(title = "处理人")
    private String handleMan;
    @Schema(title = "收货备注")
    private String receiveNote;
    @Schema(title = "收货人")
    private String receiveMan;
    @Schema(title = "退货快递公司（会员没填时后台补录，T-48①）")
    private String company;
    @Schema(title = "退货物流单号（会员没填时后台补录；退款前必须非空，T-48①）")
    private String companyNo;
    @Schema(title = "申请状态：1->退货中；2->已完成；3->已拒绝")
    private Integer status;
}
