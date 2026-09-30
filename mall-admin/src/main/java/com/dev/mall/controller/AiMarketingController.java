package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.AiOperationsPermission;
import com.dev.mall.component.MarketingCouponBuilder;
import com.dev.mall.dto.AiMarketingConfirmRequest;
import com.dev.mall.dto.SmsCouponParam;
import com.dev.mall.service.SmsCouponService;
import com.dev.mall.service.UmsAdminService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A6.2 营销建议的**落库口**（批77-4）。A6.2 原文：**AI 不直接改表/发券，运营点确认之后才落库**。
 *
 * <p>🔴 三道门，缺一不许落库：
 * <ol>
 *   <li>**后台登录态**（{@code /ai/**} 由 {@code AdminAuthWebConfig} 的 {@code /**} 守，⛔ 不在 {@code /internal/**}）；
 *       身份（{@code adminId}）只从会话取，⛔ 请求体里压根没有这个字段。</li>
 *   <li>**营销权限**（{@link AiOperationsPermission}，与换票口**同一处**判定）。</li>
 *   <li>**服务端重建 payload**（{@link MarketingCouponBuilder}）：请求体逐字段重校验，
 *       ⛔ 不信浏览器；折扣/限定商品这两类本版**明确拒**，不做错映射。</li>
 * </ol>
 *
 * <p>⛔ 不新建写口：落库走**现有**的 {@link SmsCouponService#create}（与后台 {@code POST /coupon/create} 同一条链）。
 * ⛔ {@code rationale} 不进任何落库字段（备注由 builder 写死）。
 */
@Controller
@Tag(name = "AiMarketingController", description = "AI 营销建议落库（运营确认）")
@RequestMapping("/ai/marketing")
public class AiMarketingController {

    @Autowired
    private UmsAdminService umsAdminService;
    @Autowired
    private SmsCouponService couponService;

    @Operation(summary = "确认落库一条 AI 营销建议（需后台登录态 + 营销权限；服务端重建券参数）")
    @RequestMapping(value = "/confirm", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> confirm(@RequestBody AiMarketingConfirmRequest request) {
        UserDto user = umsAdminService.getCurrentUserDto();
        if (user == null || user.getId() == null) {
            return CommonResult.failed("未取到后台登录态");
        }
        if (!AiOperationsPermission.granted(user)) {
            return CommonResult.failed(AiOperationsPermission.denyMessage());
        }
        SmsCouponParam param;
        try {
            param = MarketingCouponBuilder.build(request, new Date());
        } catch (IllegalArgumentException e) {
            // 重校验失败：把原因原样带出去（那条话是给运营看的），⛔ 不落任何东西
            return CommonResult.failed(e.getMessage());
        }
        int count = couponService.create(param);
        if (count <= 0) {
            return CommonResult.failed("优惠券没落库成功（影响行数为 0）");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("couponId", param.getId());
        data.put("name", param.getName());
        data.put("days", request.days());
        data.put("endTime", param.getEndTime());
        return CommonResult.success(data);
    }
}
