package com.dev.mall.controller;

import com.dev.mall.common.annotation.PlatformOnly;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.component.SettlementErrorCode;
import com.dev.mall.dto.MerchantBalanceView;
import com.dev.mall.dto.SettlementRunResult;
import com.dev.mall.dto.WithdrawalPayoutParam;
import com.dev.mall.dto.WithdrawalReviewParam;
import com.dev.mall.model.OmsMerchantBalanceLedger;
import com.dev.mall.model.OmsMerchantSettlement;
import com.dev.mall.model.OmsMerchantWithdrawal;
import com.dev.mall.service.MerchantSettlementAccountService;
import com.dev.mall.service.MerchantSettlementSweepService;
import com.dev.mall.service.MerchantWithdrawalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

/**
 * 平台侧结算操作（B-MT9）：P9-06 手动扫描 + P9-07~P9-14 余额/流水/结算查询、提现审核与打款。
 */
@Controller
@Tag(name = "PlatformSettlementController", description = "平台结算操作")
@RequestMapping("/admin/merchant/settlement")
@PlatformOnly
public class PlatformSettlementController {

    @Autowired
    private MerchantSettlementSweepService sweepService;
    @Autowired
    private MerchantSettlementAccountService accountService;
    @Autowired
    private MerchantWithdrawalService withdrawalService;

    @Operation(summary = "手动触发结算/冲减扫描（P9-06；费率未配置返回 409 SETTLEMENT_CONFIG_NOT_INITIALIZED）")
    @RequestMapping(value = "/run", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<SettlementRunResult> run(@RequestParam(value = "limit", required = false) Integer limit) {
        return CommonResult.success(sweepService.sweep(limit));
    }

    @Operation(summary = "查商家余额与有效费率（P9-07）")
    @RequestMapping(value = "/balance/{merchantId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<MerchantBalanceView> balance(@PathVariable Long merchantId) {
        return CommonResult.success(accountService.balance(merchantId, true));
    }

    @Operation(summary = "查商家余额流水（P9-08；merchantId 必填）")
    @RequestMapping(value = "/ledger", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsMerchantBalanceLedger>> ledger(
            @RequestParam(value = "merchantId", required = false) Long merchantId,
            @RequestParam(value = "entryType", required = false) String entryType,
            @RequestParam(value = "startTime", required = false) String startTime,
            @RequestParam(value = "endTime", required = false) String endTime,
            @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        if (merchantId == null) {
            throw new ApiException(SettlementErrorCode.SETTLEMENT_PARAM_INVALID);
        }
        return CommonResult.success(accountService.ledger(merchantId, entryType, startTime, endTime,
                pageSize, pageNum));
    }

    @Operation(summary = "查子单结算记录（P9-09；可按商家/子单/时间筛选）")
    @RequestMapping(value = "/settlements", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsMerchantSettlement>> settlements(
            @RequestParam(value = "merchantId", required = false) Long merchantId,
            @RequestParam(value = "subOrderId", required = false) Long subOrderId,
            @RequestParam(value = "startTime", required = false) String startTime,
            @RequestParam(value = "endTime", required = false) String endTime,
            @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(accountService.settlements(merchantId, subOrderId, startTime, endTime,
                pageSize, pageNum));
    }

    @Operation(summary = "平台提现列表（P9-10）")
    @RequestMapping(value = "/withdrawal/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsMerchantWithdrawal>> withdrawalList(
            @RequestParam(value = "merchantId", required = false) Long merchantId,
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "startTime", required = false) String startTime,
            @RequestParam(value = "endTime", required = false) String endTime,
            @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(withdrawalService.list(merchantId, status, startTime, endTime,
                pageSize, pageNum));
    }

    @Operation(summary = "平台提现详情（P9-11）")
    @RequestMapping(value = "/withdrawal/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<OmsMerchantWithdrawal> withdrawalDetail(@PathVariable Long id) {
        return CommonResult.success(withdrawalService.detail(null, id));
    }

    @Operation(summary = "提现审核通过（P9-12）")
    @RequestMapping(value = "/withdrawal/{id}/approve", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<OmsMerchantWithdrawal> withdrawalApprove(
            @PathVariable Long id, @RequestBody(required = false) WithdrawalReviewParam param) {
        return CommonResult.success(withdrawalService.approve(id, param));
    }

    @Operation(summary = "提现审核拒绝并解冻（P9-13）")
    @RequestMapping(value = "/withdrawal/{id}/reject", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<OmsMerchantWithdrawal> withdrawalReject(
            @PathVariable Long id, @RequestBody(required = false) WithdrawalReviewParam param) {
        return CommonResult.success(withdrawalService.reject(id, param));
    }

    @Operation(summary = "提现打款（P9-14；offline 登记凭证 / local 本地模拟通道）")
    @RequestMapping(value = "/withdrawal/{id}/payout", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<OmsMerchantWithdrawal> withdrawalPayout(
            @PathVariable Long id, @RequestBody(required = false) WithdrawalPayoutParam param) {
        return CommonResult.success(withdrawalService.payout(id, param));
    }
}
