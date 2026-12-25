package com.dev.mall.admin.auth.controller;

import cn.dev33.satoken.stp.SaTokenInfo;
import cn.hutool.core.collection.CollUtil;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.auth.dto.UmsAdminLoginParam;
import com.dev.mall.admin.auth.dto.UmsAdminParam;
import com.dev.mall.admin.auth.dto.UpdateAdminPasswordParam;
import com.dev.mall.model.UmsAdmin;
import com.dev.mall.model.UmsRole;
import com.dev.mall.admin.auth.service.UmsAdminService;
import com.dev.mall.admin.auth.service.UmsRoleService;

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
 * 后台用户管理接口：注册、登录、个人信息查询、账号增删改、角色分配。
 *
 * <p>登录接口在鉴权之前有一道多维权限流前置闸（IP / 账号 / IP+账号），命中即返回 HTTP 429；
 * 自助注册默认关闭，需显式配置 {@code mall.admin.register-enabled=true} 才开放。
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
     * 登录口的多维权限流前置闸：按 IP、账号、IP+账号三个维度在 Redis 里分别计数封顶。
     * 放在控制器而不是拦截器：账号要做计数键，而账号在请求体里，拦截器要读它得额外包一层
     * ContentCachingRequestWrapper（对所有请求生效），控制器里它天然是已解析的参数。
     */
    @Autowired
    private com.dev.mall.admin.auth.config.AdminLoginRateLimiter loginRateLimiter;
    /**
     * 限流器键里的 ip 维必须与 Sentinel 的来源解析保持一致（对端在可信代理集内才取 X-Forwarded-For 的末跳）。
     * 复用它而不是 request.getRemoteAddr()：后者经网关时恒为网关地址，ip 维会退化成
     * 全体用户共享的一个全局上限（一个人打满限额 = 所有人的登录都被挡）。
     */
    @Autowired
    private com.dev.mall.admin.auth.config.AdminRequestOriginParser adminRequestOriginParser;
    @Value("${sa-token.token-prefix}")
    private String tokenHead;
    @Value("${mall.admin.register-enabled:false}")
    private boolean registerEnabled;

    /**
     * 自助注册开关关闭时直接拒绝；成功响应不回显口令哈希。
     */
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

    /**
     * 登录成功返回 token 与 tokenHead；限流命中时返回 HTTP 429。
     */
    @Operation(summary = "登录以后返回token")
    @RequestMapping(value = "/login", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<CommonResult<?>> login(@Validated @RequestBody UmsAdminLoginParam umsAdminLoginParam,
                                                 jakarta.servlet.http.HttpServletRequest request) {
        // 前置限流闸：命中任一维封顶即返回 HTTP 429（业务码 42901）。它只决定"这一发请求给不给试"，
        // 不改变鉴权语义，口令校验与 token 签发逻辑不受影响。
        // ip 维取可信代理解析后的真实客户端地址（与 Sentinel 来源解析一致）；不能用
        // getRemoteAddr()：经网关时它是网关地址，ip 维会退化成全局共享的同一个计数桶。
        String clientIp = adminRequestOriginParser.clientIp(request);
        String blocked = loginRateLimiter.blockedReason(umsAdminLoginParam.getUsername(), clientIp);
        if (blocked != null) {
            // 命中的维度名只进日志、不进响应体，不给攻击者"哪一维到顶"的探针
            LOGGER.info("登录限流命中 dim={} ip={}", blocked, clientIp);
            return ResponseEntity.status(429)
                    .body(CommonResult.failed(com.dev.mall.admin.auth.config.AdminLoginRateLimiter.Verdict.TOO_MANY));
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

    /**
     * 修改指定用户密码。service 返回的状态码：-1 参数不合法、-2 用户不存在、-3 旧密码错误。
     */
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
