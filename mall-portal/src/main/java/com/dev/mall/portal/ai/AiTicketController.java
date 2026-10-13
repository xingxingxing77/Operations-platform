package com.dev.mall.portal.ai;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.service.UmsMemberService;
import com.dev.mall.portal.util.StpMemberUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * AI 通道换票口（批66-2）。登录态由网关强制：{@code /mall-portal/member/ai/**} 不在白名单
 * （{@code mall-gateway/src/main/resources/application.yml} 的 secure.ignore.urls），
 * 直连本服务时由 {@link UmsMemberService#getCurrentMember()} 抛 NotLoginException 兜底成 code:401。
 *
 * <p>🔴 这个方法<b>没有入参</b>：契约要求 {@code memberId} 永不出现在前端请求里，
 * 所以身份只可能来自会话。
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
        // 批344：把「登录会话」的坐标交给签发侧 —— 同一枚 Sa-Token 内换票 sessionId 恒等；
        // `is-share:false` ⇒ 重新登录发新 token ⇒ 新会话（台账 D 段 30 行，用户已拍）。
        return CommonResult.success(aiTicketService.issue(member.getId(), StpMemberUtil.getTokenValue()));
    }
}
