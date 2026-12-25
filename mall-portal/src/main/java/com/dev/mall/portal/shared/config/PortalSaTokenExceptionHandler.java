package com.dev.mall.portal.shared.config;

import com.dev.mall.common.api.CommonResult;
import cn.dev33.satoken.exception.NotLoginException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * 会员端未登录异常的兜底处理。
 *
 * <p>{@code StpMemberUtil.getSession()} 在无会员会话时抛 NotLoginException，而 mall-common 的
 * GlobalExceptionHandler 只捕获 ApiException 与参数校验类异常，这个异常放任抛出会变成 HTTP 500。
 * 这里按本项目约定转成 HTTP 200 + body code:401，与网关侧未登录响应的形状保持一致。
 */
@ControllerAdvice
@Order(0)
public class PortalSaTokenExceptionHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(PortalSaTokenExceptionHandler.class);

    @ResponseBody
    @ExceptionHandler(NotLoginException.class)
    public CommonResult handleNotLogin(NotLoginException e) {
        LOGGER.warn("会员登录态缺失：{}", e.getMessage());
        return CommonResult.unauthorized(null);
    }
}
