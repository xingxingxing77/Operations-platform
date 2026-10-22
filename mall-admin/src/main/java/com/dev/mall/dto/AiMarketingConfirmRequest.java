package com.dev.mall.dto;

import java.math.BigDecimal;

/**
 * 运营端点击「确认」时提交的营销建议。
 *
 * <p>这里的每个字段都当作不可信输入（来源是浏览器，而且源头可能被篡改）：
 * 服务端一律经 {@code MarketingCouponBuilder} 重新校验并重建为 {@code SmsCouponParam}，
 * 不把请求体直接当作优惠券落库。
 *
 * <p>字段与 mall-ai 生成的营销建议一一对应（对应 {@code app/chains/marketing.py} 的 {@code Proposal}）：
 * {@code discountKind=0} 为满减（取 {@code amount}），{@code 1} 为折扣（取 {@code percent}）。
 * {@code publishCount} 是运营的人工输入（AI 不提议发行数量），但同样要过服务端的范围校验。
 *
 * @param publishCount 发行数量（运营填；服务端 1~1000000）
 */
public record AiMarketingConfirmRequest(String name, Integer discountKind, BigDecimal amount,
                                        BigDecimal percent, BigDecimal minPoint, Integer days,
                                        Long scopeProductId, Integer publishCount) {
}
