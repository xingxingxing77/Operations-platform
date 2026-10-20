package com.dev.mall.component;

import com.dev.mall.component.OpsRepairVerifier.Result;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 🔴 R3（B-04）：网关结果结算的**四档分列**（用户令：幂等 no-op = 「他方完成」，⛔ 不入成功分子）。
 *
 * <p>被测点是 `OpsRepairGateway#settle`（私有）：它在「验证通过 + portal 回 IDEMPOTENT_SKIP」时会话：
 * 业务目标确实达成（订单已关/已付）⇒ 状态仍 VERIFIED，但结果码必须是 {@code ALREADY_PAID_OTHER}，
 * 不能写成 {@code RECONCILED}（否则仪表盘成功分子把它算成"本次修复成功"）。
 *
 * <p>⚠️ 本格只用 null 构造网关（`settle` 不碰任何字段），⛔ 不起容器、⛔ 不走 DB。
 */
class OpsRepairGatewaySettlementTest {

    private static OpsRepairGateway gateway() {
        return new OpsRepairGateway(null, null, null, null, null, null, null, null,
                30, 90, 86_400L, 300L, "secret");
    }

    private static Object settle(String conclusion, String portalOutcome) {
        return ReflectionTestUtils.invokeMethod(gateway(), "settle",
                new Result(conclusion, List.of()), portalOutcome, false);
    }

    private static Object field(Object settlement, String name) {
        return ReflectionTestUtils.getField(settlement, name);
    }

    @Test
    void verifiedWithIdempotentSkipIsLabelledAlreadyDoneOther() {
        Object s = settle(OpsRepairVerifier.VERIFIED, "ALREADY_PAID_OTHER");
        assertEquals("ALREADY_PAID_OTHER", field(s, "outcomeCode"),
                "他方完成必须单列（⛔ 写成 RECONCILED 会被算进成功分子）");
        assertEquals(4, field(s, "execStatus"), "业务目标已达成 ⇒ 执行仍是 VERIFIED(4)");
        assertEquals(7, field(s, "planTo"));
        assertEquals(4, field(s, "incidentStatus"));
    }

    @Test
    void verifiedWithoutPortalOutcomeIsThisExecutionSuccess() {
        assertEquals("RECONCILED", field(settle(OpsRepairVerifier.VERIFIED, null), "outcomeCode"));
    }

    @Test
    void failedWithAlreadyDoneOtherEscalatesWithoutCountingAsSuccess() {
        Object s = settle(OpsRepairVerifier.FAILED, "ALREADY_PAID_OTHER");
        assertEquals("ALREADY_PAID_OTHER", field(s, "outcomeCode"));
        assertEquals(6, field(s, "execStatus"), "验证不认账 ⇒ ESCALATED(6)（⛔ 不落 FAILED 也不落成功）");
    }

    /** 🔴 R3（B-04）的取码闸：portal 真实回包把 `outcome_code` 放在 `data` 里，顶层读不到也必须认。 */
    @Test
    void portalOutcomeIsReadFromEnvelopeData() {
        java.util.Map<String, Object> portalLike = java.util.Map.of(
                "code", 200, "message", "OK",
                "data", java.util.Map.of("result", "IDEMPOTENT_SKIP", "outcome_code", "ALREADY_PAID_OTHER"));
        assertEquals("ALREADY_PAID_OTHER", OpsRepairGateway.portalOutcomeOf(portalLike));
        assertEquals("RECONCILED",
                OpsRepairGateway.portalOutcomeOf(java.util.Map.of("code", 200, "outcome_code", "RECONCILED")),
                "顶层形状（网关自造信封）照旧认");
    }
}
