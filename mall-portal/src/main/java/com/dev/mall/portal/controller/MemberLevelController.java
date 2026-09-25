package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.domain.MemberLevelVo;
import com.dev.mall.portal.service.UmsMemberService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * 会员等级与权益读取口（批30 N-1）。
 *
 * <p>🔴 挂 {@code /member/**}（天然要登录段）⇒ <b>零新增网关放行</b>；身份只从会话取，
 * 入参里没有 memberId 可自报（与批29 C-1 同一条纪律）。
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
