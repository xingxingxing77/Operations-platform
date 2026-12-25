package com.dev.mall.admin.merchant.settlement.controller;

import com.dev.mall.common.annotation.PlatformOnly;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.merchant.settlement.dto.MerchantRateParam;
import com.dev.mall.admin.merchant.settlement.dto.MerchantRateView;
import com.dev.mall.admin.merchant.settlement.dto.SettlementConfigParam;
import com.dev.mall.admin.merchant.settlement.dto.SettlementConfigView;
import com.dev.mall.model.OmsMerchantRateLog;
import com.dev.mall.admin.merchant.settlement.service.MerchantSettlementConfigService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

/**
 * 平台侧结算配置与商家费率覆盖（B-MT9-1，P9-01~P9-05）。
 *
 * <p>路径在 {@code /admin/merchant/settlement/**}（经网关 {@code /mall-admin/merchant/**} 改写而来）。
 */
@Controller
@Tag(name = "PlatformSettlementConfigController", description = "平台结算配置与费率")
@RequestMapping("/admin/merchant/settlement")
@PlatformOnly
public class PlatformSettlementConfigController {

    @Autowired
    private MerchantSettlementConfigService configService;

    @Operation(summary = "读取全局结算配置（首次读取自动建默认行 configured=0）")
    @RequestMapping(value = "/config", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<SettlementConfigView> getConfig() {
        return CommonResult.success(configService.getConfig());
    }

    @Operation(summary = "修改全局结算配置（费率/最低提现额；首次保存置 configured=1）")
    @RequestMapping(value = "/config", method = RequestMethod.PUT)
    @ResponseBody
    public CommonResult<SettlementConfigView> updateConfig(@RequestBody SettlementConfigParam param) {
        return CommonResult.success(configService.updateConfig(param));
    }

    @Operation(summary = "读取商家有效费率与覆盖值")
    @RequestMapping(value = "/rate/{merchantId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<MerchantRateView> getRate(@PathVariable Long merchantId) {
        return CommonResult.success(configService.getRate(merchantId));
    }

    @Operation(summary = "设置/清除商家费率覆盖（缺省不改、clear 布尔清覆盖）")
    @RequestMapping(value = "/rate/{merchantId}", method = RequestMethod.PUT)
    @ResponseBody
    public CommonResult<MerchantRateView> updateRate(@PathVariable Long merchantId,
                                                     @RequestBody MerchantRateParam param) {
        return CommonResult.success(configService.updateRate(merchantId, param));
    }

    @Operation(summary = "费率变更记录（可按商家筛选；merchant_id=0 为全局默认）")
    @RequestMapping(value = "/rate-history", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<OmsMerchantRateLog>> rateHistory(
            @RequestParam(value = "merchantId", required = false) Long merchantId,
            @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(configService.listRateHistory(merchantId, pageSize, pageNum));
    }
}
