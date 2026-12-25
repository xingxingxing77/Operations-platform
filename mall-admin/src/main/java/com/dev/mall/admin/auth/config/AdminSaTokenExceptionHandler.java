package com.dev.mall.admin.auth.config;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.NotPermissionException;
import com.dev.mall.common.api.CommonResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * 后台登录态/权限异常的兜底，与 portal 侧处理的是同一个缺口：
 * {@code UmsAdminServiceImpl} 直接调用 {@code StpUtil.getSession()}，无后台会话时抛 NotLoginException 会变成裸 500。
 * 权限校验通常在网关的 SaTokenConfig 就拦掉了，这里的 NotPermissionException 是给直连后台端口那条路兜底。
 */
@ControllerAdvice
@Order(0)
public class AdminSaTokenExceptionHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdminSaTokenExceptionHandler.class);

    @ResponseBody
    @ExceptionHandler(NotLoginException.class)
    public CommonResult handleNotLogin(NotLoginException e) {
        LOGGER.warn("后台登录态缺失：{}", e.getMessage());
        return CommonResult.unauthorized(null);
    }

    @ResponseBody
    @ExceptionHandler(NotPermissionException.class)
    public CommonResult handleNotPermission(NotPermissionException e) {
        LOGGER.warn("后台权限不足：{}", e.getMessage());
        return CommonResult.forbidden(null);
    }
}
