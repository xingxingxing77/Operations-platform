package com.dev.mall.admin.ops.incident;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Q-P2 展示语义纯函数判据（不连库）：人话标题、中文状态/类型/域、处理阶段推导、
 * 证据摘要与旧数据保守翻译；未知值按原值回显、不编造结论。
 */
class OpsIncidentDisplayTest {

    @Test
    @DisplayName("人话标题：旧检测器模板翻成中文；新的人话标题原样保留；未知标题不丢信息")
    void humanTitleTranslatesKnownPatternsOnly() {
        assertThat(OpsIncidentDisplay.humanTitle(
                "系统作业异常：ops_ready_probe（stale/consecutive_failures_3）", "SYSTEM_JOB_STALE"))
                .isEqualTo("mall-ai 服务探活连续失败 3 次");
        assertThat(OpsIncidentDisplay.humanTitle(
                "HTTP 5xx 率超阈值：0.5000 > 0.0500（窗口 30s，1/2）", "HTTP_5XX_RATE_HIGH"))
                .isEqualTo("接口 5xx 错误率 50.0%，超过阈值 5.0%");
        assertThat(OpsIncidentDisplay.humanTitle(
                "数据库连接池耗尽：active=20.0 max=20.0 waiting=3", "DATASOURCE_POOL_EXHAUSTED"))
                .isEqualTo("数据库连接池已满（20.0/20.0）");
        assertThat(OpsIncidentDisplay.humanTitle("支付成功但订单仍处于待支付", "PAY_ORDER_MISMATCH"))
                .isEqualTo("支付成功但订单仍处于待支付");
        assertThat(OpsIncidentDisplay.humanTitle("", "UNKNOWN_TYPE")).isEqualTo("UNKNOWN_TYPE");
    }

    @Test
    @DisplayName("状态/类型/域中文名：系统类域归「系统组件」，其余派生不出为 null（不印 UNKNOWN）")
    void labelsAreChineseAndNoUnknownPlaceholder() {
        assertThat(OpsIncidentDisplay.statusLabel(1)).isEqualTo("待处理");
        assertThat(OpsIncidentDisplay.statusLabel(2)).isEqualTo("处理中");
        assertThat(OpsIncidentDisplay.statusLabel(6)).isEqualTo("已关闭");
        assertThat(OpsIncidentDisplay.statusLabel(99)).isEqualTo("未知状态");
        assertThat(OpsIncidentDisplay.typeLabel("SYSTEM_JOB_STALE")).isEqualTo("系统作业异常");
        assertThat(OpsIncidentDisplay.typeLabel("UNKNOWN_TYPE")).isEqualTo("UNKNOWN_TYPE");
        assertThat(OpsIncidentDisplay.domainLabel("A", "PAY_ORDER_MISMATCH")).isEqualTo("订单交易");
        assertThat(OpsIncidentDisplay.domainLabel("UNKNOWN", "SYSTEM_JOB_STALE")).isEqualTo("系统组件");
        assertThat(OpsIncidentDisplay.domainLabel("UNKNOWN", "PAY_ORDER_MISMATCH")).isNull();
    }

    @Test
    @DisplayName("处理阶段与待我处理：按事件/计划/最近诊断状态推导，后端字段缺失也能给出")
    void treatmentStageCoversStates() {
        assertThat(OpsIncidentDisplay.treatmentStage(1, null, null))
                .containsEntry("treatment_stage", "PENDING_DIAGNOSIS")
                .containsEntry("needs_my_action", false);
        assertThat(OpsIncidentDisplay.treatmentStage(2, null, 2))
                .containsEntry("treatment_stage", "DIAGNOSING")
                .containsEntry("treatment_stage_label", "系统诊断中");
        assertThat(OpsIncidentDisplay.treatmentStage(2, 3, 3))
                .containsEntry("treatment_stage", "AWAITING_APPROVAL")
                .containsEntry("treatment_stage_label", "诊断完成待你审批")
                .containsEntry("needs_my_action", true);
        assertThat(OpsIncidentDisplay.treatmentStage(2, 5, 3))
                .containsEntry("treatment_stage", "REPAIRING")
                .containsEntry("needs_my_action", false);
        assertThat(OpsIncidentDisplay.treatmentStage(4, null, null))
                .containsEntry("treatment_stage", "AWAITING_CLOSE_CONFIRM")
                .containsEntry("needs_my_action", true);
        assertThat(OpsIncidentDisplay.treatmentStage(6, null, null))
                .containsEntry("treatment_stage", "CLOSED")
                .containsEntry("treatment_stage_label", "已关闭");
        assertThat(OpsIncidentDisplay.treatmentStage(1, null, 4))
                .containsEntry("treatment_stage", "MANUAL")
                .containsEntry("needs_my_action", true);
    }

    @Test
    @DisplayName("decorate 追加展示字段并移除内部 latest_run_status")
    void decorateAddsFieldsAndRemovesInternalRunStatus() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("title", "系统作业异常：ops_ready_probe（stale/consecutive_failures_3）");
        row.put("type", "SYSTEM_JOB_STALE");
        row.put("status", 2);
        row.put("domain", "UNKNOWN");
        row.put("plan_status", null);
        row.put("latest_run_status", 2);

        OpsIncidentDisplay.decorate(row);

        assertThat(row).containsEntry("title_display", "mall-ai 服务探活连续失败 3 次");
        assertThat(row).containsEntry("status_label", "处理中");
        assertThat(row).containsEntry("type_label", "系统作业异常");
        assertThat(row).containsEntry("domain_label", "系统组件");
        assertThat(row).containsEntry("treatment_stage_label", "系统诊断中");
        assertThat(row).containsEntry("needs_my_action", false);
        assertThat(row).containsKey("next_suggestion");
        assertThat(row).doesNotContainKey("latest_run_status");
    }

    @Test
    @DisplayName("decorate 追加生命周期展示字段（旧字段保留；active_run_id 透传；latest_run_status 仍移除）")
    void decorateAddsLifecycleFields() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("status", 1);
        row.put("plan_status", null);
        row.put("latest_run_status", 4);
        row.put("active_run_id", 126);

        OpsIncidentDisplay.decorate(row);

        assertThat(row).containsEntry("lifecycle_stage", "AWAITING_HUMAN")
                .containsEntry("lifecycle_stage_label", "待人工处理")
                .containsEntry("treatment_stage", "MANUAL");
        assertThat(row).containsEntry("active_run_id", 126);
        assertThat(row).doesNotContainKey("latest_run_status");
    }

    @Test
    @DisplayName("证据摘要：payload.summary 优先；system-health 旧键保守翻译；未知结构返回 null")
    void evidenceSummaryHandlesOldAndNewPayloads() {
        assertThat(OpsEvidenceDisplay.summaryFromPayload("{\"summary\":\"订单待支付\"}"))
                .isEqualTo("订单待支付");
        String summary = OpsEvidenceDisplay.summaryFromPayload(
                "{\"job_id\":\"ops_ready_probe\",\"status\":\"stale\",\"reason\":\"consecutive_failures_3\","
                        + "\"last_success_at\":\"2026-12-11 20:32:00.978000\","
                        + "\"last_heartbeat_at\":\"2026-12-11 20:32:25.566000\","
                        + "\"error_code\":\"unreachable\",\"consecutive_failures\":3}");
        assertThat(summary).contains("mall-ai 服务探活连续失败 3 次")
                .contains("最后一次成功 12-11 20:32:00")
                .contains("报错：连不上（unreachable）")
                .contains("最近心跳 12-11 20:32:25");
        assertThat(OpsEvidenceDisplay.summaryFromPayload("{\"order_id\":1}")).isNull();
        assertThat(OpsEvidenceDisplay.summaryFromPayload("not-json")).isNull();
        assertThat(OpsEvidenceDisplay.summaryFromPayload(null)).isNull();
    }
}
