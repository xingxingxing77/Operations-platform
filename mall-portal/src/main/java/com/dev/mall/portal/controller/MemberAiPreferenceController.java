package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.service.MemberAiPreferenceService;
import com.dev.mall.portal.service.UmsMemberService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;

/**
 * 会员侧的 AI 偏好口（FA5 的「按你确认过的偏好」说明条 + 自助清除入口）。
 *
 * <p>🔴 **身份只从会话取**（`getCurrentMember()`），请求里**没有** memberId 这个字段 ——
 * 于是「前端塞别人的 memberId 读/清别人的偏好」这条路在形状上就不存在（与换票口同一条纪律）。
 *
 * <p>与内部口（`/internal/ai/preference`，走内部凭据 + memberId 参数）是**两条不同的通道**：
 * 会员侧认登录态、服务侧认内部凭据。这就是 §3.4 那条"双要素鉴权"的落地形状。
 */
@Controller
@Tag(name = "MemberAiPreferenceController", description = "会员 AI 跨会话偏好（FA5）")
@RequestMapping("/member/ai")
public class MemberAiPreferenceController {

    @Autowired
    private UmsMemberService memberService;

    @Autowired
    private MemberAiPreferenceService preferenceService;

    @Operation(summary = "读当前会员的 AI 偏好（需会员登录态；无偏好回空对象）")
    @RequestMapping(value = "/preference", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> read() {
        UmsMember member = memberService.getCurrentMember();
        return CommonResult.success(preferenceService.read(member.getId()));
    }

    @Operation(summary = "会员自助清除 AI 偏好（需会员登录态；软删 + 置空，不是物理删除）")
    @RequestMapping(value = "/preference/clear", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> clear() {
        UmsMember member = memberService.getCurrentMember();
        int rows = preferenceService.clear(member.getId());
        return CommonResult.success(Map.of("cleared", rows));
    }
}
