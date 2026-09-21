package com.dev.mall.portal.config;

import com.dev.mall.common.api.CommonResult;
import cn.dev33.satoken.exception.NotLoginException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * 会员登录态异常的兜底（T-40）。
 * 改前 `StpMemberUtil.getSession()` 在无会员会话时抛 NotLoginException，而 mall-common 的
 * GlobalExceptionHandler 只兜 ApiException/校验类三种 ⇒ 一路裸抛成 HTTP 500（B3 实测过直连 :8085 的形态）。
 * 按本仓约定改成 HTTP 200 + body code:401，与网关侧的未登录响应形状一致。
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
