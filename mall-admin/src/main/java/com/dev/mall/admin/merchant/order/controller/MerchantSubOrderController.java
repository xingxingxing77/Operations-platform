package com.dev.mall.admin.merchant.order.controller;

import com.dev.mall.common.annotation.MerchantScoped;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.admin.merchant.order.dto.SubOrderShipParam;
import com.dev.mall.model.OmsSubOrder;
import com.dev.mall.admin.merchant.order.service.MerchantSubOrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

/**
 * 商家面子单接口（B-MT4 / 接口清单 M4-01~M4-03）：列表、详情、发货。
 *
 * <p>归属只从 {@link MerchantContext} 取，查询参数/请求体里的 merchantId 不参与；
 * 资源不属于当前商家统一 404，状态冲突返回 409（由 {@code MerchantHttpStatusAdvice} 落真 HTTP 状态）。
 */
@Controller
@Tag(name = "MerchantSubOrderController", description = "商家子单管理")
@RequestMapping("/merchant/sub-order")
@MerchantScoped
public class MerchantSubOrderController {

    @Autowired
    private MerchantSubOrderService merchantSubOrderService;

    @Operation(summary = "商家子单列表（只返回当前商家；可按状态/子单号或父单号筛选）")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsSubOrder>> list(@RequestParam(value = "status", required = false) Integer status,
                                                       @RequestParam(value = "keyword", required = false) String keyword,
                                                       @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
                                                       @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(CommonPage.restPage(
                merchantSubOrderService.list(merchantId, status, keyword, pageSize, pageNum)));
    }

    @Operation(summary = "商家子单详情（含明细；非当前商家 404）")
    @RequestMapping(value = "/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<OmsSubOrder> detail(@PathVariable Long id) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(merchantSubOrderService.detail(merchantId, id));
    }

    @Operation(summary = "商家给自己的子单发货（status 1→2；非本商家 404、状态冲突 409）")
    @RequestMapping(value = "/{id}/ship", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Integer> ship(@PathVariable Long id, @RequestBody SubOrderShipParam param) {
        Long merchantId = MerchantContext.require().getMerchantId();
        int count = merchantSubOrderService.ship(merchantId, id,
                param == null ? null : param.getDeliveryCompany(),
                param == null ? null : param.getDeliverySn());
        return CommonResult.success(count);
    }
}
