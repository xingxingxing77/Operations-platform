package com.dev.mall.admin.ai.dto;

/**
 * 运营人员换票的请求体：mall-admin 通过内部接口向 mall-portal 换取 AI 票时使用。
 *
 * <p>字段只有 adminId 与可选的 ttlSeconds。scope 不作为入参：它由服务端按运营票固定下发
 * （portal 侧 {@code AiTicketService.OPERATOR_SCOPE}），否则"能否发起营销动作"就交给了
 * 调用方决定。ttlSeconds 只允许收窄有效期、不能放宽：portal 侧按 1~{@code mall.ai.ticket-ttl-seconds}
 * 校验，不传时使用默认 300 秒。
 *
 * <p>不复用 portal 的 {@code AiTicketOperatorParam}：两个模块不共享 DTO
 * （mall-admin 对 mall-portal 只有 Feign 依赖），与 {@code PortalCommentAiClient} 的做法一致，
 * 请求体在 mall-admin 侧自持一份、响应按 {@code Map} 接收。
 */
public record AiTicketOperatorRequest(Long adminId, Integer ttlSeconds) {
}
