package com.dev.mall.portal.ai;

/**
 * 运营换票的入参（内部口，批77-2）。
 *
 * <p>🔴 **scope 永不入参**：scope 由服务端按运营票那一档固定下发，⛔ 不许调用方指定 ——
 * 那等于把「能不能发起营销动作」交给调用方决定，票的权限面就不再由签发端说了算。
 *
 * <p>{@code ttlSeconds}（MO-D104-WO-2.5）：可选，**只许收窄**（1 ~ {@code mall.ai.ticket-ttl-seconds}，
 * 缺省/null = 既有 300 s）。新增它的唯一理由 = 04 §A3:66 的 SSE 一次性票契约要求 60 s 短票；
 * ⛔ 不借这个字段放宽有效期。
 */
public record AiTicketOperatorParam(Long adminId, Integer ttlSeconds) {
}
