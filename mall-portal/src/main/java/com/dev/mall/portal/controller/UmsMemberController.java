package com.dev.mall.portal.controller;

import cn.dev33.satoken.stp.SaTokenInfo;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.dto.MemberPasswordUpdateParam;
import com.dev.mall.portal.service.UmsMemberService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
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
 * 会员登录注册管理Controller
 */
@Controller
@Tag(name = "UmsMemberController", description = "会员登录注册管理")
@RequestMapping("/sso")
public class UmsMemberController {
    @Autowired
    private UmsMemberService memberService;
    @Value("${sa-token.token-prefix}")
    private String tokenHead;
    @Value("${mall.member.auth-code-echo:false}")
    private boolean authCodeEcho;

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
        // 批30 N-8：不再直接 return 实体 —— 那样 BCrypt 散列会整份回显进浏览器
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
        // 批29 第二步 C-4：scene 分键（register | pwd-reset）。🔴 参数可选且默认 register —— H5 现在不传它，
        // 做成必填会把线上注册流程当场打死。
        String authCode = memberService.generateAuthCode(telephone, scene);
        if (authCodeEcho) {
            return CommonResult.success(authCode, "获取验证码成功");
        }
        return CommonResult.success(null, "验证码已生成，未开启回显（本地演示需设 mall.member.auth-code-echo=true）");
    }

    @Operation(summary = "修改密码（已登录，取会话身份）")
    @RequestMapping(value = "/password/update", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updatePassword(@RequestBody MemberPasswordUpdateParam param) {
        // 批29 甲组 C-1 取代旧的 /sso/updatePassword（D-1 删除，不留兼容层）。
        // 旧口三处不合格：入参是客户端自报 telephone、验证码没有投递通道却被当成唯一的门、改完不踢会话。
        memberService.updatePassword(param);
        return CommonResult.success(null, "密码修改成功，请用新密码重新登录");
    }
}
