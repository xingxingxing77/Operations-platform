package com.dev.mall.portal.ai.dto;

/**
 * 运营人员换票的入参（内部接口）。
 *
 * <p>scope 永远不作为入参：scope 由服务端按运营票固定下发，调用方不能指定 ——
 * 否则"能否发起营销动作"就交给了调用方决定，票的权限边界不再由签发端控制。
 *
 * <p>{@code ttlSeconds} 可选，只允许收窄有效期（取值 1 ~ {@code mall.ai.ticket-ttl-seconds}，
 * 缺省/null 时使用默认 300 秒）。新增这个字段是为了满足需要 60 秒短票的 SSE 一次性票场景，
 * 不能借它放宽有效期。
 */
public record AiTicketOperatorParam(Long adminId, Integer ttlSeconds) {
}
