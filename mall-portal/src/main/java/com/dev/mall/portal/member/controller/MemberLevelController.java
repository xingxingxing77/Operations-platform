package com.dev.mall.portal.member.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.member.domain.MemberLevelVo;
import com.dev.mall.portal.member.service.UmsMemberService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * 会员等级与权益查询接口。
 *
 * <p>路径挂在 {@code /member/**} 下，天然要求登录后才能访问，网关不需要为它新增放行规则；
 * 会员身份只从登录会话中获取，请求参数里没有 memberId，无法冒用他人身份查询。
 */
@Controller
@Tag(name = "MemberLevelController", description = "会员等级与权益")
@RequestMapping("/member/level")
public class MemberLevelController {

    @Autowired
    private UmsMemberService memberService;

    @Operation(summary = "当前会员的等级名、下一级与六项权益")
    @RequestMapping(value = "/current", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<MemberLevelVo> current() {
        return CommonResult.success(memberService.getCurrentLevel());
    }
}
