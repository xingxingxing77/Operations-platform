package com.dev.mall.portal.ai;

/**
 * 运营换票的入参（内部口，批77-2）。
 *
 * <p>🔴 **只有 `adminId` 一个字段**：scope 由服务端按运营票那一档固定下发，⛔ 不许调用方指定 ——
 * 那等于把「能不能发起营销动作」交给调用方决定，票的权限面就不再由签发端说了算。
 */
public record AiTicketOperatorParam(Long adminId) {
}
