package com.dev.mall.admin.shared.client;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.ai.dto.AiTicketOperatorRequest;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.util.Map;

/**
 * 运营 AI 票的服务端转调客户端。
 *
 * <p>为什么需要这一跳：运营人员是 {@code ums_admin} 表里的管理员账号，登录态在 mall-admin 侧，
 * 而签发票据的入口只有 mall-portal 一处（{@code POST /internal/ai/ticket/operator}，签票凭据不外发）。
 * 该内部接口由请求头 {@code X-Mall-Internal-Token} 保护，这把令牌只能保存在服务端；
 * 因此浏览器调用的是 mall-admin 自己带登录态的换票接口，再由本客户端在服务端转调 mall-portal。
 *
 * <p>Feign 走服务发现直连提供方、不经过网关，所以内部令牌请求头必须由客户端配置自己带上：
 * 复用 {@code PortalRefundFeignConfig} 统一注入。不要在方法上手写请求头——漏带一个参数，
 * 调到的就是一条没有凭据的内部接口。
 *
 * <p>{@code contextId} 必需：项目中已有 {@code PortalRefundClient} / {@code PortalCommentAiClient}
 * 两个同样指向 {@code mall-portal} 的 {@code @FeignClient}，不区分 contextId 会因
 * {@code FeignClientSpecification} 的 bean 名重复而冲突。
 */
@FeignClient(name = "mall-portal", contextId = "portalAiTicket", configuration = PortalRefundFeignConfig.class)
public interface PortalAiTicketClient {

    /**
     * 换发运营票。响应按 {@code Map} 接（票的形状由 portal 的 {@code AiTicket} 定义，
     * 两模块不共享 DTO：{@code ticket / expiresIn / sessionId / scope}）。
     */
    @RequestMapping(value = "/internal/ai/ticket/operator", method = RequestMethod.POST)
    CommonResult<Map<String, Object>> operator(@RequestBody AiTicketOperatorRequest request);
}
