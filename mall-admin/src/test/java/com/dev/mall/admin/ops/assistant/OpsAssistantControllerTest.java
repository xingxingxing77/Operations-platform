package com.dev.mall.admin.ops.assistant;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * X-P2 只读运维助手控制器纯逻辑判据：上下文解析类型校验、建议步骤动作过滤、
 * 降级选项不编造模型、上下文裁剪脱敏。
 */
class OpsAssistantControllerTest {

    @Test
    void parseContextAcceptsFourKnownKeysAndIgnoresUnknown() {
        OpsAssistantController.ContextRequest req = OpsAssistantController.parseContext(Map.of(
                "plan_id", 1187L,
                "incident_no", "INC-1",
                "run_id", 45,
                "order_sn", "SN-1",
                "operator", "attacker"
        ));
        assertThat(req.planId).isEqualTo(1187L);
        assertThat(req.incidentNo).isEqualTo("INC-1");
        assertThat(req.runId).isEqualTo(45L);
        assertThat(req.orderSn).isEqualTo("SN-1");
    }

    @Test
    void parseContextRejectsWrongTypesAndOutOfRange() {
        assertThatThrownBy(() -> OpsAssistantController.parseContext(List.of("plan_id")))
                .isInstanceOf(OpsAssistantController.ContextError.class)
                .hasMessageContaining("context 必须是对象");

        assertThatThrownBy(() -> OpsAssistantController.parseContext(Map.of("plan_id", "1187")))
                .isInstanceOf(OpsAssistantController.ContextError.class)
                .hasMessageContaining("plan_id 必须是正整数");
        assertThatThrownBy(() -> OpsAssistantController.parseContext(Map.of("plan_id", 0L)))
                .isInstanceOf(OpsAssistantController.ContextError.class)
                .hasMessageContaining("plan_id 必须是正整数");
        assertThatThrownBy(() -> OpsAssistantController.parseContext(Map.of("run_id", 1.5)))
                .isInstanceOf(OpsAssistantController.ContextError.class)
                .hasMessageContaining("run_id 必须是正整数");
        assertThatThrownBy(() -> OpsAssistantController.parseContext(Map.of("incident_no", "  ")))
                .isInstanceOf(OpsAssistantController.ContextError.class)
                .hasMessageContaining("incident_no 必须是 1~64 字符字符串");
        assertThatThrownBy(() -> OpsAssistantController.parseContext(Map.of("order_sn", 12)))
                .isInstanceOf(OpsAssistantController.ContextError.class)
                .hasMessageContaining("order_sn 必须是 1~64 字符字符串");
        assertThatThrownBy(() -> OpsAssistantController.parseContext(Map.of("incident_no", "x".repeat(65))))
                .isInstanceOf(OpsAssistantController.ContextError.class)
                .hasMessageContaining("incident_no 必须是 1~64 字符字符串");
    }

    @Test
    void parseContextEmptyOrNullMeansNoContext() {
        OpsAssistantController.ContextRequest empty = OpsAssistantController.parseContext(null);
        assertThat(empty.planId).isNull();
        assertThat(empty.incidentNo).isNull();
        assertThat(empty.runId).isNull();
        assertThat(empty.orderSn).isNull();
        assertThat(OpsAssistantController.parseContext(Map.of()).planId).isNull();
    }

    @Test
    void filterStepsDropsUnregisteredAndInvalidActions() {
        List<Map<String, Object>> raw = new ArrayList<>();
        raw.add(Map.of("label", "查看事件详情"));
        raw.add(Map.of("label", "对账退款", "action", "reconcile_refund_status"));
        raw.add(Map.of("label", "直接审批执行", "action", "approve_repair_plan"));
        raw.add(Map.of("label", "  ", "action", "reconcile_order_payment"));
        raw.add(Map.of("label", "x".repeat(201)));
        raw.add(Map.of("label", "空动作", "action", " "));

        List<Map<String, Object>> out = OpsAssistantController.filterSteps(
                raw, Set.of("reconcile_refund_status", "reconcile_order_payment"));
        assertThat(out).hasSize(2);
        assertThat(out.get(0)).containsEntry("label", "查看事件详情")
                .containsEntry("read_only", true)
                .doesNotContainKey("action");
        assertThat(out.get(1)).containsEntry("label", "对账退款")
                .containsEntry("action", "reconcile_refund_status")
                .containsEntry("read_only", true);
    }

    @Test
    void filterStepsCapsAtEightAndIgnoresNonList() {
        List<Map<String, Object>> raw = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            raw.add(Map.of("label", "建议" + i));
        }
        assertThat(OpsAssistantController.filterSteps(raw, Set.of())).hasSize(8);
        assertThat(OpsAssistantController.filterSteps(null, Set.of())).isEmpty();
        assertThat(OpsAssistantController.filterSteps("not-a-list", Set.of())).isEmpty();
    }

    @Test
    void fallbackOptionsReportsUnavailableWithoutFakeModels() {
        Map<String, Object> out = OpsAssistantController.fallbackOptions();
        assertThat(out)
                .containsEntry("available", false)
                .containsEntry("reason", "ASSISTANT_UNAVAILABLE")
                .containsEntry("default_model", null);
        assertThat((List<?>) out.get("models")).isEmpty();
        assertThat((List<?>) out.get("agents")).isEmpty();
    }

    @Test
    void boundedContextStripsSensitiveKeysAndClamps() {
        Object out = OpsAssistantController.bounded(Map.of(
                "plan", Map.of("id", 1, "password", "secret", "raw_prompt", "hidden"),
                "token", "tok",
                "text", "y".repeat(900),
                "list", List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21)
        ), 0);
        assertThat(out).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) out;
        assertThat(map).doesNotContainKeys("token");
        assertThat(map.get("text").toString()).hasSize(501).endsWith("…");
        assertThat((List<?>) map.get("list")).hasSize(20);
        @SuppressWarnings("unchecked")
        Map<String, Object> plan = (Map<String, Object>) map.get("plan");
        assertThat(plan).doesNotContainKeys("password", "raw_prompt");
        assertThat(plan).containsEntry("id", 1);
    }

}
