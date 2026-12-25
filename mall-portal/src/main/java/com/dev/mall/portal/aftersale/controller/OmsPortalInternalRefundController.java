package com.dev.mall.portal.aftersale.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.security.InternalAuthInterceptor;
import com.dev.mall.model.OmsRefundSideEffectFailLog;
import com.dev.mall.portal.aftersale.dto.RefundContext;
import com.dev.mall.portal.payment.service.AlipayRefundService;
import com.dev.mall.portal.aftersale.service.RefundSideEffectService;

import java.util.List;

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
 * 退款执行的内部接口，只给 mall-admin 通过 Feign 调用，不对外暴露。
 *
 * <p>必须有凭据的原因：Feign 走 Nacos 服务发现<strong>直连提供者、不经过网关</strong>，
 * 网关的登录态与白名单在这里全部不适用；而服务端口实际可被本机 IP 直连
 * （mall-admin 实测绑定 {@code 0.0.0.0:8080}），没有凭据的内部接口等于把退款这类资金动作
 * 挂在一个不鉴权的端口上。
 *
 * <p>凭据校验由 {@link InternalAuthInterceptor} 承担：路径前缀 {@code /internal/**} 由
 * {@code InternalAuthConfig} 统一注册，新增内部接口无需单独登记。
 *
 * <p>与已删除的 C 端退款入口不同，这里<strong>不做会员归属校验</strong>：
 * 操作人是后台管理员，与申请单上的会员用户名不属于同一身份模型；
 * 资金动作的把关由内部凭据 + 后台登录态 + 后台权限共同承担，
 * {@code operator} 只作为审计字段记入日志。
 */
@Controller
@Hidden
@Tag(name = "OmsPortalInternalRefundController", description = "退款执行（内部接口，服务间调用）")
@RequestMapping("/internal/returnApply")
public class OmsPortalInternalRefundController {

    @Autowired
    private AlipayRefundService alipayRefundService;
    @Autowired
    private RefundSideEffectService refundSideEffectService;

    @Operation(summary = "执行退款（内部接口：需 X-Mall-Internal-Token，且 alipay.refund.enabled=true）")
    @RequestMapping(value = "/{id}/refund", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<RefundContext> refund(@PathVariable Long id,
                                              @RequestParam(value = "operator", required = false) String operator) {
        return CommonResult.success(alipayRefundService.refund(id, operator));
    }

    @Operation(summary = "退款副作用失败账列表（内部接口）")
    @RequestMapping(value = "/side-effect-fail/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<OmsRefundSideEffectFailLog>> sideEffectFailList(
            @RequestParam(value = "status", defaultValue = "0") Integer status,
            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        return CommonResult.success(refundSideEffectService.listByStatus(status, limit));
    }

    @Operation(summary = "重试单条退款副作用失败记录（内部接口）")
    @RequestMapping(value = "/side-effect-fail/{id}/retry", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Integer> retrySideEffectFail(@PathVariable Long id) {
        return CommonResult.success(refundSideEffectService.retryFailLog(id));
    }
}
