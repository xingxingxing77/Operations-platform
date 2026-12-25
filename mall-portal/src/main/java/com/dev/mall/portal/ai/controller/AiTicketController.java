package com.dev.mall.portal.ai.controller;

import com.dev.mall.portal.ai.dto.AiTicket;
import com.dev.mall.portal.ai.service.AiTicketService;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.member.service.UmsMemberService;
import com.dev.mall.portal.shared.util.StpMemberUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * AI 短期票换发入口。登录态由网关强制：{@code /mall-portal/member/ai/**} 不在网关白名单
 * （mall-gateway 配置的 secure.ignore.urls）里；绕过网关直连本服务时，由
 * {@link UmsMemberService#getCurrentMember()} 抛 NotLoginException 兜底返回 code:401。
 *
 * <p>换票接口<b>没有入参</b>：契约要求 memberId 永不出现在前端请求里，所以身份只能来自登录会话。
 */
@Controller
@Tag(name = "AiTicketController", description = "AI 短期票换发")
@RequestMapping("/member/ai")
public class AiTicketController {

    @Autowired
    private UmsMemberService memberService;
    @Autowired
    private AiTicketService aiTicketService;

    @Operation(summary = "换发 AI 短期票（需会员登录态，无入参）")
    @RequestMapping(value = "/ticket", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<AiTicket> ticket() {
        UmsMember member = memberService.getCurrentMember();
        // 传入登录 token 让 sessionId 与登录会话绑定：同一 token 反复换票得到同一 sessionId，
        // 票过期后重新换票仍延续对话历史；重新登录发新 token，即得到新会话。
        return CommonResult.success(aiTicketService.issue(member.getId(), StpMemberUtil.getTokenValue()));
    }
}
