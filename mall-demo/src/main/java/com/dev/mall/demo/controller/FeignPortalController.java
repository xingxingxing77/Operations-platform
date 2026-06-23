package com.dev.mall.demo.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.demo.service.FeignPortalService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

/**
 * Feign调用mall-portal接口示例
 */
@Tag(name = "FeignPortalController", description = "Feign调用mall-portal接口示例")
@RestController
@RequestMapping("/feign/portal")
public class FeignPortalController {

    @Autowired
    private FeignPortalService portalService;

    @Operation(summary = "前台会员列表登录")
    @PostMapping("/login")
    public CommonResult login(@RequestParam String username, @RequestParam String password) {
        return portalService.login(username,password);
    }

    @Operation(summary = "获取购物车列表")
    @GetMapping("/cartList")
    public CommonResult cartList() {
        return portalService.list();
    }
}
