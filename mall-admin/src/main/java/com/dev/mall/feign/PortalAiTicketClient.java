package com.dev.mall.feign;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.dto.AiTicketOperatorRequest;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.util.Map;

/**
 * 运营 AI 票的转调口（批77-3，(a2) 裁决）。
 *
 * <p>为什么要转这一跳：运营是 {@code ums_admin}，登录态在 mall-admin，而**签票端只有 mall-portal 一处**
 * （{@code POST /internal/ai/ticket/operator}，密钥面不扩散）。这个内部口由 {@code X-Mall-Internal-Token} 守（D41），
 * 那把凭据只能待在服务端 ⇒ 浏览器打的是本仓那枚**带登录态**的换票口，由本客户端在服务端转调。
 *
 * <p>⚠️ Feign 经服务发现**直连提供者、不过网关**，所以凭据头必须自己带 —— 复用 {@code PortalRefundFeignConfig}
 * （⛔ 不在方法上手写请求头：漏一个参数就是一条没有凭据的内部口）。
 *
 * <p>🔴 {@code contextId} 必需：本仓已有两个也叫 {@code mall-portal} 的 {@code @FeignClient}
 * （{@code PortalRefundClient} / {@code PortalCommentAiClient}），不区分 contextId 会撞
 * {@code FeignClientSpecification} 的 bean 名。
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
