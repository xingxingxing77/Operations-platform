package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.service.MemberAiPreferenceService;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会员 AI 偏好的**内部读写口**（mall-ai 用）。
 *
 * <p>挂 {@code /internal/**} ⇒ 由 `InternalAuthConfig` 统一要 `X-Mall-Internal-Token`（D41）。
 *
 * <p>🔴 **授权边界**：本口不做登录态校验（服务间调用没有会员登录态），所以 {@code memberId} 是参数。
 * 唯一正确的调用方式 = **mall-ai 从票里解出 memberId 再传**；⛔ 绝不许把用户请求里的 member_id 直传进来。
 * 这与会员侧那条「请求里根本没有 memberId 字段」是同一条边界的两个半边（`plan/08` 批74 判据④ 的越权对照测的就是它）。
 */
@Controller
@Hidden
@Tag(name = "InternalAiPreferenceController", description = "会员 AI 偏好的内部读写口（mall-ai 用）")
@RequestMapping("/internal/ai/preference")
public class InternalAiPreferenceController {

    @Autowired
    private MemberAiPreferenceService preferenceService;

    @Operation(summary = "读某会员的 AI 偏好（内部接口；memberId 必须来自票）")
    @RequestMapping(value = "", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> read(@RequestParam Long memberId) {
        return CommonResult.success(preferenceService.read(memberId));
    }

    @Operation(summary = "写某会员的 AI 偏好（内部接口；白名单外键会被丢弃）")
    @RequestMapping(value = "", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> write(@RequestBody Map<String, Object> body) {
        Object rawMember = body.get("memberId");
        if (rawMember == null) {
            return CommonResult.failed("memberId 不能为空");
        }
        Long memberId = Long.valueOf(String.valueOf(rawMember));
        Object raw = body.get("preferences");
        Map<String, Object> preferences = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                preferences.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        return CommonResult.success(preferenceService.write(memberId, preferences));
    }
}
