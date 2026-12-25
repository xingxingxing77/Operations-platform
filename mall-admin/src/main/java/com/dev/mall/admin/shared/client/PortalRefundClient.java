package com.dev.mall.admin.shared.client;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.order.dto.PortalRefundResult;
import com.dev.mall.model.OmsRefundSideEffectFailLog;

import java.util.List;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 退款执行侧的 Feign 客户端，把 mall-admin 的退款请求转发给 mall-portal 执行。
 *
 * <p>为什么退款要绕这一圈而不是在 mall-admin 里直接调支付宝：
 * 通道验签所需的应用私钥只配在 mall-portal，若 admin 也配一份就有了两套凭据，
 * 轮换时要同时改两处、漏一处就等于用旧密钥签名。所以「订单/支付/退款」相关的通道调用都收在 portal。
 *
 * <p>Feign 经服务发现<strong>直连提供者、不经过网关</strong>，所以本请求必须带
 * {@code X-Mall-Internal-Token}（常量在 {@code InternalAuthInterceptor.HEADER}）。
 * 该头由 {@code PortalRefundFeignConfig} 统一注入：新增走 mall-portal 的内部客户端时，
 * 在这里的 {@code configuration} 里挂上同一个类即可，不要在每个方法上手写请求头——
 * 手写漏一个参数，就是一个没有凭据的内部接口。
 *
 * <p>{@code operator} 是给 portal 侧留审计用的后台管理员用户名。它<strong>不是</strong>鉴权依据
 * （鉴权只看内部令牌），portal 也不会拿它去校验订单归属。
 */
@FeignClient(name = "mall-portal", configuration = PortalRefundFeignConfig.class)
public interface PortalRefundClient {

    /**
     * 执行退款。通道侧失败由 portal 抛业务异常，返回到调用方是
     * {@code HTTP 200 + body code:500}（项目统一失败体），调用方必须读 body 的 code，不能只看 HTTP 状态码。
     */
    @RequestMapping(value = "/internal/returnApply/{id}/refund", method = RequestMethod.POST)
    CommonResult<PortalRefundResult> refund(@PathVariable("id") Long id,
                                            @RequestParam("operator") String operator);

    @RequestMapping(value = "/internal/returnApply/side-effect-fail/list", method = RequestMethod.GET)
    CommonResult<List<OmsRefundSideEffectFailLog>> listSideEffectFailLogs(
            @RequestParam("status") Integer status, @RequestParam("limit") int limit);

    @RequestMapping(value = "/internal/returnApply/side-effect-fail/{id}/retry", method = RequestMethod.POST)
    CommonResult<Integer> retrySideEffectFailLog(@PathVariable("id") Long id);
}
