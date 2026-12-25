package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.repair.OpsRepairVerifier;

import com.dev.mall.admin.ops.repair.OpsRepairGateway;

import com.dev.mall.admin.ops.repair.OpsRepairVerifier.Result;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 网关结果结算要把几种结局分列：本次修复成功、他方已完成、验证不认账。
 * 幂等跳过（订单已经被关闭或支付，不是这次做的）算「他方完成」，不计入成功数。
 *
 * <p>被测点是私有方法 {@code OpsRepairGateway#settle}：验证通过、且 portal 回 {@code IDEMPOTENT_SKIP} 时，
 * 业务目标确实达成（订单已关/已付）⇒ 执行状态仍是 VERIFIED，但结果码必须是 {@code ALREADY_PAID_OTHER}，
 * 不能写成 {@code RECONCILED}，否则运维仪表盘会把这次算成「本次修复成功」。
 *
 * <p>结算只依据入参计算，不读网关的任何字段，因此直接拿 null 构造网关即可，不需要容器和数据库。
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

    /** P6-2：网关在目标态已一致时自造 IDEMPOTENT_SKIP / ALREADY_CONSISTENT 回包，必须同样记「他方完成」。 */
    @Test
    void verifiedWithNoopResultWordsIsLabelledAlreadyDoneOther() {
        for (String noopWord : List.of("IDEMPOTENT_SKIP", "ALREADY_CONSISTENT")) {
            Object s = settle(OpsRepairVerifier.VERIFIED, noopWord);
            assertEquals("ALREADY_PAID_OTHER", field(s, "outcomeCode"), "no-op 结果词：" + noopWord);
            assertEquals(4, field(s, "execStatus"), "业务目标已达成 ⇒ VERIFIED(4)：" + noopWord);
            assertEquals(7, field(s, "planTo"));
            assertEquals(4, field(s, "incidentStatus"));
        }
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

    /** 取结果码时两处都要认：portal 的真实回包把 {@code outcome_code} 放在 {@code data} 里，顶层读不到也要能取到。 */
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
