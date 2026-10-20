package com.dev.mall.portal.controller;

import com.dev.mall.portal.service.OpsOrderCloseService;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 🔴 R3（B-04）：关单口必须把「本次收口」与「他方完成」在**结果码**上分开。
 *
 * <p>缺陷原形：控制器只回 {@code data.result}（CLOSED / IDEMPOTENT_SKIP），而网关读的是信封上的
 * {@code outcome_code} ⇒ 幂等 no-op 被当成「本次修复成功」（违反 04 §A1 的分列口径）。
 * 现在两种 result 分别映射到 {@code RECONCILED} / {@code ALREADY_PAID_OTHER}，且落在 {@code data} 里
 * （网关 R3 起同时认顶层与 data 两种形状）。
 */
class InternalOpsOrderCloseControllerOutcomeTest {

    private static Map<String, Object> closeWith(String result) {
        OpsOrderCloseService service = mock(OpsOrderCloseService.class);
        when(service.close(any()))
                .thenReturn(new OpsOrderCloseService.Outcome(result, 11L, 4, "CLOSED".equals(result)));
        InternalOpsOrderCloseController controller = new InternalOpsOrderCloseController();
        ReflectionTestUtils.setField(controller, "opsOrderCloseService", service);

        OpsOrderCloseService.OrderCloseRequest request = new OpsOrderCloseService.OrderCloseRequest();
        request.setOrderId(11L);
        request.setExpectStatus(1);
        ResponseEntity<Map<String, Object>> response = controller.close(request, "idem-1");
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.getBody().get("data");
        return data;
    }

    @Test
    void thisExecutionCloseIsReconciled() {
        assertEquals("RECONCILED", closeWith("CLOSED").get("outcome_code"));
    }

    @Test
    void idempotentSkipIsLabelledAlreadyDoneOther() {
        Map<String, Object> data = closeWith("IDEMPOTENT_SKIP");
        assertEquals("IDEMPOTENT_SKIP", data.get("result"), "portal 自己的结果语义不变");
        assertEquals("ALREADY_PAID_OTHER", data.get("outcome_code"),
                "他方完成必须单列（⛔ 写成 RECONCILED 会被算进成功分子）");
    }
}
