package com.dev.mall.dto;

import java.math.BigDecimal;

/**
 * 运营点「确认」时提交的营销建议（批77-4）。
 *
 * <p>🔴 **这里的每个字段都当作"不可信输入"**（来源是浏览器，而且源头可能被改），
 * 服务端一律走 {@code MarketingCouponBuilder} **重校验 + 重建**成 {@code SmsCouponParam}，
 * ⛔ 不把请求体直接当券落库。见 {@code docs/api/ai.md} §13。
 *
 * <p>字段与 mall-ai 的建议卡一一对应（`app/chains/marketing.py` 的 `Proposal`）：
 * {@code discountKind=0} 满减（用 {@code amount}）／{@code 1} 折扣（用 {@code percent}）。
 * ⚠️ {@code publishCount} 是**运营输入**（AI 不提案数量），但同样过服务端的界。
 *
 * @param publishCount 发行数量（运营填；服务端 1~1000000）
 */
public record AiMarketingConfirmRequest(String name, Integer discountKind, BigDecimal amount,
                                        BigDecimal percent, BigDecimal minPoint, Integer days,
                                        Long scopeProductId, Integer publishCount) {
}
