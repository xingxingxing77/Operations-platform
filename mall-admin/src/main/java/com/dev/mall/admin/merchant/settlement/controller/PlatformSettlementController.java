package com.dev.mall.admin.merchant.settlement.controller;

import com.dev.mall.common.annotation.PlatformOnly;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.shared.SettlementErrorCode;
import com.dev.mall.admin.merchant.settlement.dto.InvoiceIssueParam;
import com.dev.mall.admin.merchant.settlement.dto.InvoiceRejectParam;
import com.dev.mall.admin.merchant.settlement.dto.MerchantBalanceView;
import com.dev.mall.admin.merchant.settlement.dto.SettlementRunResult;
import com.dev.mall.admin.merchant.settlement.dto.StatementGenerateParam;
import com.dev.mall.admin.merchant.settlement.dto.WithdrawalPayoutParam;
import com.dev.mall.admin.merchant.settlement.dto.WithdrawalReviewParam;
import com.dev.mall.model.OmsMerchantBalanceLedger;
import com.dev.mall.model.OmsMerchantInvoice;
import com.dev.mall.model.OmsMerchantSettlement;
import com.dev.mall.model.OmsMerchantStatement;
import com.dev.mall.model.OmsMerchantWithdrawal;
import com.dev.mall.admin.merchant.settlement.service.MerchantInvoiceService;
import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementAccountService;
import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementSweepService;
import com.dev.mall.admin.merchant.settlement.service.MerchantStatementService;
import com.dev.mall.admin.merchant.settlement.service.MerchantWithdrawalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 平台侧结算操作（B-MT9）：P9-06 手动扫描、P9-07~P9-14 余额/流水/结算查询与提现审核打款、
 * P9-15~P9-17 月结单生成/查询、P9-18~P9-21 发票查询/开票/拒绝。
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
    @Autowired
    private MerchantStatementService statementService;
    @Autowired
    private MerchantInvoiceService invoiceService;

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

    @Operation(summary = "生成月结单（P9-15；只允许已结束月份，merchantId 可空表示批量）")
    @RequestMapping(value = "/statement/generate", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<List<OmsMerchantStatement>> statementGenerate(
            @RequestBody(required = false) StatementGenerateParam body,
            @RequestParam(value = "month", required = false) String month,
            @RequestParam(value = "merchantId", required = false) Long merchantId) {
        String targetMonth = body != null && body.getMonth() != null ? body.getMonth() : month;
        Long targetMerchant = body != null && body.getMerchantId() != null ? body.getMerchantId() : merchantId;
        return CommonResult.success(statementService.generate(targetMonth, targetMerchant));
    }

    @Operation(summary = "平台月结单列表（P9-16；可按商家/月份筛选）")
    @RequestMapping(value = "/statement/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsMerchantStatement>> statementList(
            @RequestParam(value = "merchantId", required = false) Long merchantId,
            @RequestParam(value = "month", required = false) String month,
            @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(statementService.list(merchantId, month, pageSize, pageNum));
    }

    @Operation(summary = "平台月结单详情（P9-17）")
    @RequestMapping(value = "/statement/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<OmsMerchantStatement> statementDetail(@PathVariable Long id) {
        return CommonResult.success(statementService.detailForPlatform(id));
    }

    @Operation(summary = "平台发票申请列表（P9-18；可按商家/月份/状态筛选）")
    @RequestMapping(value = "/invoice/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsMerchantInvoice>> invoiceList(
            @RequestParam(value = "merchantId", required = false) Long merchantId,
            @RequestParam(value = "month", required = false) String month,
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(invoiceService.list(merchantId, month, status, pageSize, pageNum));
    }

    @Operation(summary = "平台发票申请详情（P9-19）")
    @RequestMapping(value = "/invoice/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<OmsMerchantInvoice> invoiceDetail(@PathVariable Long id) {
        return CommonResult.success(invoiceService.detailForPlatform(id));
    }

    @Operation(summary = "登记开票（P9-20；仅待开票可处理）")
    @RequestMapping(value = "/invoice/{id}/issue", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<OmsMerchantInvoice> invoiceIssue(
            @PathVariable Long id, @RequestBody(required = false) InvoiceIssueParam param) {
        return CommonResult.success(invoiceService.issue(id, param));
    }

    @Operation(summary = "拒绝开票（P9-21；仅待开票可处理）")
    @RequestMapping(value = "/invoice/{id}/reject", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<OmsMerchantInvoice> invoiceReject(
            @PathVariable Long id, @RequestBody(required = false) InvoiceRejectParam param) {
        return CommonResult.success(invoiceService.reject(id, param));
    }
}
