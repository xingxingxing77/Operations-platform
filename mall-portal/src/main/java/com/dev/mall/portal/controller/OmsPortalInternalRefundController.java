package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.security.InternalAuthInterceptor;
import com.dev.mall.portal.domain.RefundContext;
import com.dev.mall.portal.service.AlipayRefundService;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * 退款执行侧的内部接口（只给 mall-admin 经 Feign 调用，不对外）。
 *
 * <p>为什么必须有凭据：Feign 走 Nacos 服务发现<strong>直连提供者、不经过网关</strong>，
 * 所以网关的登录态与白名单在这里全部不适用；而 admin 实测绑定 {@code 0.0.0.0:8080} 且可被本机 IP 直连
 * （{@code T-13} 的取证），没有凭据的内部接口等于把资损动作挂在一个不鉴权的端口上。
 *
 * <p>凭据校验落在 {@link InternalAuthInterceptor}：路径前缀 {@code /internal/**} 由
 * {@code InternalAuthConfig} 统一注册，新增内部接口不需要再来登记一次。
 *
 * <p>⚠️ 与已删除的 C 端入口的区别：这里<strong>不做会员归属校验</strong>（D41/D42）。
 * 操作人是后台管理员，与申请单上的会员用户名不属于同一身份模型；
 * 出钱动作的把关改由「内部凭据 + 后台登录态 + 后台权限」承担，
 * {@code operator} 只作为审计字段落日志。
 */
@Controller
@Hidden
@Tag(name = "OmsPortalInternalRefundController", description = "退款执行（内部接口，服务间调用）")
@RequestMapping("/internal/returnApply")
public class OmsPortalInternalRefundController {

    @Autowired
    private AlipayRefundService alipayRefundService;

    @Operation(summary = "执行退款（内部接口：需 X-Mall-Internal-Token，且 alipay.refund.enabled=true）")
    @RequestMapping(value = "/{id}/refund", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<RefundContext> refund(@PathVariable Long id,
                                              @RequestParam(value = "operator", required = false) String operator) {
        return CommonResult.success(alipayRefundService.refund(id, operator));
    }
}
