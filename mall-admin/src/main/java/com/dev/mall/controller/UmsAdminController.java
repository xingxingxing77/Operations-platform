package com.dev.mall.controller;

import cn.dev33.satoken.stp.SaTokenInfo;
import cn.hutool.core.collection.CollUtil;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.dto.UmsAdminLoginParam;
import com.dev.mall.dto.UmsAdminParam;
import com.dev.mall.dto.UpdateAdminPasswordParam;
import com.dev.mall.model.UmsAdmin;
import com.dev.mall.model.UmsRole;
import com.dev.mall.service.UmsAdminService;
import com.dev.mall.service.UmsRoleService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 后台用户管理
 */
@Controller
@Tag(name = "UmsAdminController", description = "后台用户管理")
@RequestMapping("/admin")
public class UmsAdminController {

    private static final Logger LOGGER = LoggerFactory.getLogger(UmsAdminController.class);

    @Autowired
    private UmsAdminService adminService;
    @Autowired
    private UmsRoleService roleService;
    /**
     * 批326 · RL3 第二层「乙」：登录口多维权前置闸（IP / 账号 / IP+账号，Redis 多维奇；D101）。
     * 放在控制器而不是拦截器：账号要做桶键，而账号在请求体里 —— 拦截器里为读它得包一层
     * ContentCachingRequestWrapper（对所有请求生效的工装），控制器里它天然是已解析的参数。
     */
    @Autowired
    private com.dev.mall.component.AdminLoginRateLimiter loginRateLimiter;
    /**
     * 批334：限流器键里的 ip 维必须与 Sentinel 来源轴**同口径**（对端 ∈ 可信集才取 XFF 末跳）。
     * 复用它而不是 `request.getRemoteAddr()` —— 后者经网关时恒为网关地址，ip 维会退化成
     * **全体用户共享的全局上限**（一个人把 40/min 打满 = 全场登录被挡）。
     */
    @Autowired
    private com.dev.mall.config.AdminRequestOriginParser adminRequestOriginParser;
    @Value("${sa-token.token-prefix}")
    private String tokenHead;
    @Value("${mall.admin.register-enabled:false}")
    private boolean registerEnabled;

    @Operation(summary = "用户注册")
    @RequestMapping(value = "/register", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<UmsAdmin> register(@Validated @RequestBody UmsAdminParam umsAdminParam) {
        if (!registerEnabled) {
            return CommonResult.failed("后台自助注册未开启（仅本地 dev 设 mall.admin.register-enabled=true）");
        }
        UmsAdmin umsAdmin = adminService.register(umsAdminParam);
        if (umsAdmin == null) {
            return CommonResult.failed();
        }
        //不把 BCrypt 口令哈希回显进响应体（dev 开着自助注册时实测会整条带出来）
        umsAdmin.setPassword(null);
        return CommonResult.success(umsAdmin);
    }

    @Operation(summary = "登录以后返回token")
    @RequestMapping(value = "/login", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<CommonResult<?>> login(@Validated @RequestBody UmsAdminLoginParam umsAdminLoginParam,
                                                 jakarta.servlet.http.HttpServletRequest request) {
        // 批326 · RL3 第二层「乙」：前置限流闸 —— 命中任一维封顶 ⇒ **真 HTTP 429 + code:42901**（D18 句柄）。
        // ⛔ 不改鉴权语义：这道闸只决定"这一发给不给试"，口令校验/发 token 一个字没动。
        // 批334：ip 维用**可信代理解析后的真实客户端**（与 Sentinel 来源轴同口径）；⛔ 不再用
        // getRemoteAddr() —— 经网关时它是网关地址，三维里的 ip 维会退化成全局 40/min 的共享桶。
        String clientIp = adminRequestOriginParser.clientIp(request);
        String blocked = loginRateLimiter.blockedReason(umsAdminLoginParam.getUsername(), clientIp);
        if (blocked != null) {
            // ⛔ 维度名只进日志、不进响应体（不给攻击者"哪一维到顶"的探针）
            LOGGER.info("登录限流命中 dim={} ip={}", blocked, clientIp);
            return ResponseEntity.status(429)
                    .body(CommonResult.failed(com.dev.mall.component.AdminLoginRateLimiter.Verdict.TOO_MANY));
        }
        SaTokenInfo saTokenInfo  = adminService.login(umsAdminLoginParam.getUsername(), umsAdminLoginParam.getPassword());
        if (saTokenInfo  == null) {
            return ResponseEntity.ok(CommonResult.validateFailed("用户名或密码错误"));
        }
        Map<String, String> tokenMap = new HashMap<>();
        tokenMap.put("token", saTokenInfo.getTokenValue() );
        tokenMap.put("tokenHead", tokenHead+" ");
        return ResponseEntity.ok(CommonResult.success(tokenMap));
    }

    @Operation(summary = "获取当前登录用户信息")
    @RequestMapping(value = "/info", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult getAdminInfo() {
        UmsAdmin umsAdmin = adminService.getCurrentAdmin();
        Map<String, Object> data = new HashMap<>();
        data.put("username", umsAdmin.getUsername());
        data.put("menus", roleService.getMenuList(umsAdmin.getId()));
        data.put("icon", umsAdmin.getIcon());
        List<UmsRole> roleList = adminService.getRoleList(umsAdmin.getId());
        if(CollUtil.isNotEmpty(roleList)){
            List<String> roles = roleList.stream().map(UmsRole::getName).collect(Collectors.toList());
            data.put("roles",roles);
        }
        return CommonResult.success(data);
    }

    @Operation(summary = "登出功能")
    @RequestMapping(value = "/logout", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult logout() {
        adminService.logout();
        return CommonResult.success(null);
    }

    @Operation(summary = "根据用户名或姓名分页获取用户列表")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<UmsAdmin>> list(@RequestParam(value = "keyword", required = false) String keyword,
                                                   @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
                                                   @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        List<UmsAdmin> adminList = adminService.list(keyword, pageSize, pageNum);
        return CommonResult.success(CommonPage.restPage(adminList));
    }

    @Operation(summary = "获取指定用户信息")
    @RequestMapping(value = "/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<UmsAdmin> getItem(@PathVariable Long id) {
        UmsAdmin admin = adminService.getItem(id);
        return CommonResult.success(admin);
    }

    @Operation(summary = "修改指定用户信息")
    @RequestMapping(value = "/update/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult update(@PathVariable Long id, @RequestBody UmsAdmin admin) {
        int count = adminService.update(id, admin);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "修改指定用户密码")
    @RequestMapping(value = "/updatePassword", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updatePassword(@RequestBody UpdateAdminPasswordParam updatePasswordParam) {
        int status = adminService.updatePassword(updatePasswordParam);
        if (status > 0) {
            return CommonResult.success(status);
        } else if (status == -1) {
            return CommonResult.failed("提交参数不合法");
        } else if (status == -2) {
            return CommonResult.failed("找不到该用户");
        } else if (status == -3) {
            return CommonResult.failed("旧密码错误");
        } else {
            return CommonResult.failed();
        }
    }

    @Operation(summary = "删除指定用户信息")
    @RequestMapping(value = "/delete/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult delete(@PathVariable Long id) {
        int count = adminService.delete(id);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "修改帐号状态")
    @RequestMapping(value = "/updateStatus/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateStatus(@PathVariable Long id,@RequestParam(value = "status") Integer status) {
        UmsAdmin umsAdmin = new UmsAdmin();
        umsAdmin.setStatus(status);
        int count = adminService.update(id,umsAdmin);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "给用户分配角色")
    @RequestMapping(value = "/role/update", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateRole(@RequestParam("adminId") Long adminId,
                                   @RequestParam("roleIds") List<Long> roleIds) {
        int count = adminService.updateRole(adminId, roleIds);
        if (count >= 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "获取指定用户的角色")
    @RequestMapping(value = "/role/{adminId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<UmsRole>> getRoleList(@PathVariable Long adminId) {
        List<UmsRole> roleList = adminService.getRoleList(adminId);
        return CommonResult.success(roleList);
    }
}
