package com.dev.mall.dto;

/**
 * 运营换票的请求体（mall-admin → mall-portal 的内部口，批77-3）。
 *
 * <p>🔴 **只有 `adminId` 与可选的 `ttlSeconds`**：scope 由服务端按运营票那一档固定下发（portal 侧
 * {@code AiTicketService.OPERATOR_SCOPE}），⛔ 浏览器/调用方都不许指定 scope —— 那等于把
 * "能不能发起营销动作"交给调用方决定。{@code ttlSeconds} 只收窄有效期、不能放宽：
 * portal 侧按 1~{@code mall.ai.ticket-ttl-seconds} 校验，缺省 = 既有 300 s。
 *
 * <p>为什么不在本仓复用 portal 的 {@code AiTicketOperatorParam}：两个模块不共享 DTO
 * （mall-admin 对 mall-portal 只有 Feign 依赖），照 {@code PortalCommentAiClient} 那条惯例，
 * 请求体在本仓自持一份、响应按 {@code Map} 接。
 */
public record AiTicketOperatorRequest(Long adminId, Integer ttlSeconds) {
}
