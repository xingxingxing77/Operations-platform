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
 * 会员 AI 偏好的内部读写接口（供 mall-ai 服务间调用）。
 *
 * <p>挂在 {@code /internal/**} 下，由 InternalAuthConfig 统一校验内部令牌 {@code X-Mall-Internal-Token}。
 *
 * <p>授权边界：本接口不做会员登录态校验（服务间调用没有登录态），因此 {@code memberId} 由调用方作为参数传入。
 * 唯一正确的调用方式是 mall-ai 从 AI 票据中解出 memberId 后传入；绝不能把用户请求里的 member_id 直接转发进来，
 * 否则等于开放了以任意会员身份读写偏好的越权口。会员侧的对应约束是"换票请求参数里没有 memberId 字段"，
 * 两者是同一条边界的两个半边。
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

    /**
     * 写某会员的 AI 偏好：从 body 里取 memberId 与 preferences 键值对，转成字符串键的 Map 后交给 service；
     * 白名单之外的偏好键会被丢弃。
     */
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
