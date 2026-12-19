package com.dev.mall.controller;

import com.dev.mall.common.annotation.PlatformOnly;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.dto.SettlementRunResult;
import com.dev.mall.service.MerchantSettlementSweepService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

/**
 * 平台侧结算操作（B-MT9）：当前提供手动触发结算/冲减扫描（P9-06），余额/提现/月结单/发票接口在后续批次追加。
 */
@Controller
@Tag(name = "PlatformSettlementController", description = "平台结算操作")
@RequestMapping("/admin/merchant/settlement")
@PlatformOnly
public class PlatformSettlementController {

    @Autowired
    private MerchantSettlementSweepService sweepService;

    @Operation(summary = "手动触发结算/冲减扫描（费率未配置返回 409 SETTLEMENT_CONFIG_NOT_INITIALIZED）")
    @RequestMapping(value = "/run", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<SettlementRunResult> run(@RequestParam(value = "limit", required = false) Integer limit) {
        return CommonResult.success(sweepService.sweep(limit));
    }
}
