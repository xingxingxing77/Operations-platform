package com.dev.mall.controller;

import com.dev.mall.common.annotation.MerchantScoped;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.dto.MerchantBalanceView;
import com.dev.mall.dto.WithdrawalApplyParam;
import com.dev.mall.model.OmsMerchantBalanceLedger;
import com.dev.mall.model.OmsMerchantSettlement;
import com.dev.mall.model.OmsMerchantWithdrawal;
import com.dev.mall.service.MerchantSettlementAccountService;
import com.dev.mall.service.MerchantWithdrawalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

/**
 * 商家面结算与提现接口（B-MT9-3 / 接口清单 M9-01~M9-07）。
 *
 * <p>归属只从 {@link MerchantContext} 取；请求参数里的 merchantId 不参与查询/扣款。
 * 非当前商家的提现详情/取消统一 404（MERCHANT_RESOURCE_NOT_FOUND）。
 */
@Controller
@Tag(name = "MerchantSettlementController", description = "商家结算与提现")
@RequestMapping("/merchant/settlement")
@MerchantScoped
public class MerchantSettlementController {

    @Autowired
    private MerchantSettlementAccountService accountService;
    @Autowired
    private MerchantWithdrawalService withdrawalService;

    @Operation(summary = "商家余额与有效费率（M9-01）")
    @RequestMapping(value = "/balance", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<MerchantBalanceView> balance() {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(accountService.balance(merchantId, false));
    }

    @Operation(summary = "商家余额流水分页（M9-02；可按类型/时间筛选）")
    @RequestMapping(value = "/ledger", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsMerchantBalanceLedger>> ledger(
            @RequestParam(value = "entryType", required = false) String entryType,
            @RequestParam(value = "startTime", required = false) String startTime,
            @RequestParam(value = "endTime", required = false) String endTime,
            @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(accountService.ledger(merchantId, entryType, startTime, endTime,
                pageSize, pageNum));
    }

    @Operation(summary = "商家子单结算记录分页（M9-03）")
    @RequestMapping(value = "/settlements", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsMerchantSettlement>> settlements(
            @RequestParam(value = "subOrderId", required = false) Long subOrderId,
            @RequestParam(value = "startTime", required = false) String startTime,
            @RequestParam(value = "endTime", required = false) String endTime,
            @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(accountService.settlements(merchantId, subOrderId, startTime, endTime,
                pageSize, pageNum));
    }

    @Operation(summary = "申请提现（M9-04；余额不足/低于最低额/欠款拒绝）")
    @RequestMapping(value = "/withdrawal/apply", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<OmsMerchantWithdrawal> withdrawalApply(@RequestBody WithdrawalApplyParam param) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(withdrawalService.apply(merchantId, param));
    }

    @Operation(summary = "商家提现列表（M9-05）")
    @RequestMapping(value = "/withdrawal/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsMerchantWithdrawal>> withdrawalList(
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "startTime", required = false) String startTime,
            @RequestParam(value = "endTime", required = false) String endTime,
            @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(withdrawalService.list(merchantId, status, startTime, endTime,
                pageSize, pageNum));
    }

    @Operation(summary = "提现详情（M9-06；非当前商家 404）")
    @RequestMapping(value = "/withdrawal/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<OmsMerchantWithdrawal> withdrawalDetail(@PathVariable Long id) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(withdrawalService.detail(merchantId, id));
    }

    @Operation(summary = "取消待审核提现（M9-07；仅待审核可取消）")
    @RequestMapping(value = "/withdrawal/{id}/cancel", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<OmsMerchantWithdrawal> withdrawalCancel(@PathVariable Long id) {
        Long merchantId = MerchantContext.require().getMerchantId();
        return CommonResult.success(withdrawalService.cancel(merchantId, id));
    }
}
