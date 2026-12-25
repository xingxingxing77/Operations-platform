package com.dev.mall.portal.ops.service;

import com.dev.mall.portal.ops.controller.InternalOpsOrderCloseController;

import com.dev.mall.portal.ops.service.OpsOrderCloseService;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证关单接口把「本次由自己关闭」与「他方已经完成」在结果码上分开返回。
 *
 * <p>缺陷原形：控制器只回 {@code data.result}（CLOSED / IDEMPOTENT_SKIP），而调用方网关读的是外层信封上的
 * {@code outcome_code}，于是幂等空操作会被当成「本次修复成功」，两种情况混为一谈。
 * 现在两种 result 分别映射到 {@code RECONCILED} 与 {@code ALREADY_PAID_OTHER}，且落在 {@code data} 里
 * （网关同时接受顶层与 data 两种响应形状）。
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
