package com.dev.mall.portal.member.controller;

import cn.dev33.satoken.stp.SaTokenInfo;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.member.dto.MemberCancelParam;
import com.dev.mall.portal.member.dto.MemberPasswordResetConfirmParam;
import com.dev.mall.portal.member.dto.MemberPasswordResetRequestParam;
import com.dev.mall.portal.member.dto.MemberPasswordUpdateParam;
import com.dev.mall.portal.member.dto.MemberProfileUpdateParam;
import com.dev.mall.portal.member.service.UmsMemberService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.HashMap;
import java.util.Map;

/**
 * 会员登录注册管理接口：注册、登录、登出、验证码发送、密码找回与修改、资料编辑、自助注销。
 * 需要身份的接口（改密、改资料、注销等）一律从登录会话取当前会员，入参不提供 memberId。
 */
@Controller
@Tag(name = "UmsMemberController", description = "会员登录注册管理")
@RequestMapping("/sso")
public class UmsMemberController {
    @Autowired
    private UmsMemberService memberService;
    @Value("${sa-token.token-prefix}")
    private String tokenHead;

    @Operation(summary = "会员注册")
    @RequestMapping(value = "/register", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult register(@RequestParam String username,
                                 @RequestParam String password,
                                 @RequestParam String telephone,
                                 @RequestParam String authCode) {
        memberService.register(username, password, telephone, authCode);
        return CommonResult.success(null,"注册成功");
    }

    @Operation(summary = "会员登录")
    @RequestMapping(value = "/login", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult login(@RequestParam String username,
                              @RequestParam String password) {
        SaTokenInfo saTokenInfo  = memberService.login(username, password);
        if (saTokenInfo  == null) {
            return CommonResult.validateFailed("用户名或密码错误");
        }
        Map<String, String> tokenMap = new HashMap<>();
        tokenMap.put("token", saTokenInfo.getTokenValue() );
        tokenMap.put("tokenHead", tokenHead+" ");
        return CommonResult.success(tokenMap);
    }

    @Operation(summary = "获取会员信息")
    @RequestMapping(value = "/info", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult info() {
        // 返回裁剪后的会员信息投影，避免把密码散列等敏感字段整份回显给浏览器
        return CommonResult.success(memberService.getCurrentMemberForDisplay());
    }

    @Operation(summary = "登出功能")
    @RequestMapping(value = "/logout", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult logout() {
        memberService.logout();
        return CommonResult.success(null);
    }

    @Operation(summary = "获取验证码")
    @RequestMapping(value = "/getAuthCode", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult getAuthCode(@RequestParam String telephone,
                                    @RequestParam(required = false) String scene) {
        // scene 区分验证码用途（register | pwd-reset）；参数可选且默认 register——H5 端目前不传它，
        // 做成必填会破坏现有注册流程。
        // 响应体永远不回显验证码：把凭据印进 HTTP 响应是安全漏洞；开发取码走 mall.sms.channel=logging 的日志输出。
        memberService.sendAuthCode(telephone, scene);
        return CommonResult.success(null, "验证码已发送至该手机号");
    }

    @Operation(summary = "找回密码 · 第一步：申请重置凭据（匿名，反枚举）")
    @RequestMapping(value = "/password/reset/request", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult resetPasswordRequest(@RequestBody MemberPasswordResetRequestParam param,
                                             HttpServletRequest request) {
        memberService.requestPasswordReset(param == null ? null : param.getTelephone(), request.getRemoteAddr());
        // 提示语与手机号是否已注册无关：两种分支的响应体逐字节相同。
        // 不在这里加"该账号不存在"之类的区分性文案——那会把这条匿名接口变成账号枚举器。
        return CommonResult.success(null, "若该手机号已注册，重置凭据已发送");
    }

    @Operation(summary = "找回密码 · 第二步：提交重置凭据与新密码（匿名）")
    @RequestMapping(value = "/password/reset/confirm", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult resetPasswordConfirm(@RequestBody MemberPasswordResetConfirmParam param,
                                             HttpServletRequest request) {
        memberService.confirmPasswordReset(param, request.getRemoteAddr());
        return CommonResult.success(null, "密码重置成功，请用新密码登录");
    }

    @Operation(summary = "修改密码（已登录，取会话身份）")
    @RequestMapping(value = "/password/update", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updatePassword(@RequestBody MemberPasswordUpdateParam param) {
        // 取代旧的 /sso/updatePassword。旧接口三处不合格：被改账号由客户端自报 telephone、
        // 验证码没有真实投递通道却作为唯一校验、改完不登出已有会话。
        memberService.updatePassword(param);
        return CommonResult.success(null, "密码修改成功，请用新密码重新登录");
    }

    @Operation(summary = "编辑会员资料（已登录，只认七个字段）")
    @RequestMapping(value = "/profile/update", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateProfile(@RequestBody MemberProfileUpdateParam param) {
        // 接口挂 /sso/** 且不在网关免登录名单里，天然要求会员登录态；身份只从登录会话取。
        memberService.updateProfile(param);
        // 回读走裁剪掉敏感字段的投影：前端改完立刻能刷新，且不会带回密码散列
        return CommonResult.success(memberService.getCurrentMemberForDisplay(), "资料已更新");
    }

    @Operation(summary = "会员自助注销（已登录，口令再校验 + 显式确认）")
    @RequestMapping(value = "/member/cancel", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult cancelMember(@RequestBody MemberCancelParam param) {
        // 接口挂 /sso/** 且不在网关免登录名单里，天然要求会员登录态；身份只从登录会话取
        //（入参 MemberCancelParam 里没有 memberId 可自报）。成功后该会员全部会话已作废。
        memberService.cancelMember(param);
        return CommonResult.success(null, "账号已注销，所有登录会话已失效");
    }
}
