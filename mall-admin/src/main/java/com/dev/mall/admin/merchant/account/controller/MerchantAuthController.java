package com.dev.mall.admin.merchant.account.controller;

import com.dev.mall.common.annotation.MerchantScoped;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.admin.merchant.account.dto.MerchantLoginParam;
import com.dev.mall.admin.merchant.account.dto.MerchantLoginResult;
import com.dev.mall.admin.merchant.account.dto.MerchantProfile;
import com.dev.mall.admin.merchant.account.dto.MerchantRegisterParam;
import com.dev.mall.model.UmsMenu;
import com.dev.mall.admin.merchant.account.service.MerchantService;
import com.dev.mall.admin.merchant.account.security.StpMerchantUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 商家面账号接口：登录、登出、当前商家资料与商家菜单（B-MT1）。
 *
 * <p>路径落在服务内 {@code /merchant/**}（经网关 {@code /mall-merchant/merchant/**} 转发）；
 * 除公开的 {@code POST /merchant/login} 与 {@code POST /merchant/register} 外，都由
 * {@code MerchantAuthInterceptor} 校验商家令牌并写入 {@code MerchantContext}，
 * 控制器与下游服务只从上下文取 merchantId，忽略请求里自报的值。
 */
@Controller
@Tag(name = "MerchantAuthController", description = "商家账号与菜单")
@RequestMapping("/merchant")
public class MerchantAuthController {

    @Autowired
    private MerchantService merchantService;

    /**
     * 商家登录：成功返回 token/tokenHead 与商家身份；失败回真 HTTP 401，不伪装成业务 200。
     */
    @Operation(summary = "商家登录")
    @RequestMapping(value = "/login", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<CommonResult<?>> login(@Validated @RequestBody MerchantLoginParam param) {
        MerchantLoginResult result = merchantService.login(param.getUsername(), param.getPassword());
        if (!result.isSuccess()) {
            return ResponseEntity.status(401).body(
                    CommonResult.failed(401L, result.getFailureCode() + ": " + result.getFailureMessage(), null));
        }
        return ResponseEntity.ok(CommonResult.success(authPayload(result)));
    }

    /**
     * 商家注册（注册即登录）：成功直接返回与登录同形的 token/tokenHead 与商家身份。
     * 用户名重复由服务层抛 409（{@code MERCHANT_USERNAME_TAKEN}），参数不合法走既有参数校验响应。
     */
    @Operation(summary = "商家注册（注册即登录）")
    @RequestMapping(value = "/register", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> register(@Validated @RequestBody MerchantRegisterParam param) {
        return CommonResult.success(authPayload(merchantService.register(param)));
    }

    private static Map<String, Object> authPayload(MerchantLoginResult result) {
        Map<String, Object> data = new HashMap<>();
        data.put("token", result.getToken());
        data.put("tokenHead", result.getTokenHead());
        data.put("merchantId", result.getMerchantId());
        data.put("username", result.getUsername());
        data.put("role", result.getRole());
        return data;
    }

    @Operation(summary = "商家登出（只注销当前商家令牌，不触碰平台会话）")
    @RequestMapping(value = "/logout", method = RequestMethod.POST)
    @ResponseBody
    @MerchantScoped
    public CommonResult logout() {
        StpMerchantUtil.logout();
        return CommonResult.success(null);
    }

    /** 当前商家资料；merchantId 只从商家令牌建立的上下文取，query/body 自报值不参与查询。 */
    @Operation(summary = "当前商家资料")
    @RequestMapping(value = "/profile", method = RequestMethod.GET)
    @ResponseBody
    @MerchantScoped
    public CommonResult<MerchantProfile> profile() {
        return CommonResult.success(merchantService.profile(MerchantContext.require()));
    }

    /** 商家侧菜单：SQL 固定过滤 realm='merchant'，不会返回平台菜单。 */
    @Operation(summary = "商家菜单")
    @RequestMapping(value = "/menus", method = RequestMethod.GET)
    @ResponseBody
    @MerchantScoped
    public CommonResult<List<UmsMenu>> menus() {
        return CommonResult.success(merchantService.listMerchantMenus());
    }
}
