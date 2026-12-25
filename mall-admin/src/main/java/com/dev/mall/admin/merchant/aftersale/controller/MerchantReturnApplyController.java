package com.dev.mall.admin.merchant.aftersale.controller;

import com.dev.mall.common.annotation.MerchantScoped;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.admin.aftersale.dto.OmsReturnApplyQueryParam;
import com.dev.mall.admin.order.dto.OmsUpdateStatusParam;
import com.dev.mall.admin.order.dto.PortalRefundResult;
import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.admin.aftersale.service.OmsOrderReturnApplyService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

/**
 * 商家面售后接口（B-MT5 / 接口清单 M5-01~M5-04）：列表、详情、更新状态、发起退款。
 *
 * <p>商家归属只从 {@link MerchantContext} 取；不在当前商家的申请统一 404，状态冲突 409。
 */
@Controller
@Tag(name = "MerchantReturnApplyController", description = "商家售后管理")
@RequestMapping("/merchant/return-apply")
@MerchantScoped
public class MerchantReturnApplyController {

    @Autowired
    private OmsOrderReturnApplyService returnApplyService;

    @Operation(summary = "商家售后列表（只返回当前商家；M5-01）")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsOrderReturnApply>> list(@ParameterObject OmsReturnApplyQueryParam queryParam,
                                                                @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize,
                                                                @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(CommonPage.restPage(
                returnApplyService.listByMerchant(merchantId, queryParam, pageSize, pageNum)));
    }

    @Operation(summary = "商家售后详情（含子单/明细/退款字段；非当前商家 404；M5-02）")
    @RequestMapping(value = "/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<OmsOrderReturnApply> detail(@PathVariable Long id) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(returnApplyService.getMerchantItem(merchantId, id));
    }

    @Operation(summary = "商家更新售后状态（合法来源状态条件更新；M5-03）")
    @RequestMapping(value = "/update/status/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateStatus(@PathVariable Long id, @RequestBody OmsUpdateStatusParam statusParam) {
        Long merchantId = MerchantContext.require().getMerchantId();
        int count = returnApplyService.updateMerchantStatus(merchantId, id, statusParam);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "商家对自有售后发起退款（归属校验后转 portal；M5-04）")
    @RequestMapping(value = "/{id}/refund", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<PortalRefundResult> refund(@PathVariable Long id) {
        MerchantContext.Identity identity = MerchantContext.require();
        return CommonResult.success(returnApplyService.refundByMerchant(
                identity.getMerchantId(), id, identity.getUsername()));
    }
}
