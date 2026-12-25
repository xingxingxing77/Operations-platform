package com.dev.mall.admin.merchant.account.controller;

import com.dev.mall.common.annotation.PlatformOnly;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.merchant.account.dto.MerchantAuditLog;
import com.dev.mall.model.UmsMerchant;
import com.dev.mall.admin.merchant.account.service.MerchantAuditService;
import com.dev.mall.admin.merchant.account.service.MerchantService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

/**
 * 平台侧商家管理：商家列表、审核通过、禁用（B-MT1）。
 *
 * <p>路径在服务内 {@code /admin/merchant/**}（经网关 {@code /mall-admin/merchant/**} 改写而来），
 * 由 {@code AdminAuthWebConfig} 以平台 {@code StpUtil} 登录态守护；⛔ 商家令牌访问这里会被
 * 拒为 403（MERCHANT_REALM_FORBIDDEN），不进入服务方法。
 */
@Controller
@Tag(name = "PlatformMerchantController", description = "平台商家管理")
@RequestMapping("/admin/merchant")
@PlatformOnly
public class PlatformMerchantController {

    @Autowired
    private MerchantService merchantService;

    @Autowired
    private MerchantAuditService merchantAuditService;

    @Operation(summary = "商家列表")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<UmsMerchant>> list(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(merchantService.listMerchants(keyword, status, pageSize, pageNum));
    }

    @Operation(summary = "审核通过商家")
    @RequestMapping(value = "/{id}/approve", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Integer> approve(@PathVariable Long id) {
        return CommonResult.success(merchantService.approve(id));
    }

    @Operation(summary = "禁用商家并吊销其商家会话")
    @RequestMapping(value = "/{id}/disable", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Integer> disable(@PathVariable Long id) {
        return CommonResult.success(merchantService.disable(id));
    }

    @Operation(summary = "商家操作审计日志（只读；平台管理员）")
    @RequestMapping(value = "/audit", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<MerchantAuditLog>> audit(
            @RequestParam(value = "merchantId", required = false) Long merchantId,
            @RequestParam(value = "operatorUsername", required = false) String operatorUsername,
            @RequestParam(value = "action", required = false) String action,
            @RequestParam(value = "targetId", required = false) String targetId,
            @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(
                merchantAuditService.list(merchantId, operatorUsername, action, targetId, pageSize, pageNum));
    }
}
