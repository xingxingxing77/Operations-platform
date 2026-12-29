package com.dev.mall.admin.ops.incident;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 事件生命周期九态派生（单一真值表见 08-接口与数据契约 §2.2）。
 *
 * <p>纯函数判据：先命中先返回；入参允许 null（旧行/无计划/无诊断）。
 */
class OpsLifecycleDisplayTest {

    @Test
    @DisplayName("已归档/已关闭/已解决 优先级最高")
    void closedAndResolvedWin() {
        assertThat(OpsLifecycleDisplay.stage(6, null, null, false))
                .containsEntry("lifecycle_stage", "CLOSED")
                .containsEntry("lifecycle_stage_label", "已关闭");
        assertThat(OpsLifecycleDisplay.stage(4, 3, 3, false))
                .containsEntry("lifecycle_stage", "RESOLVED")
                .containsEntry("lifecycle_stage_label", "已解决");
        assertThat(OpsLifecycleDisplay.stage(4, 3, 3, true))
                .containsEntry("lifecycle_stage", "ARCHIVED")
                .containsEntry("lifecycle_stage_label", "已归档");
    }

    @Test
    @DisplayName("计划状态驱动：验证中/修复执行中/结论待审批/已解决/待人工处理")
    void planStages() {
        assertThat(OpsLifecycleDisplay.stage(2, 6, 3, false))
                .containsEntry("lifecycle_stage", "VERIFYING");
        assertThat(OpsLifecycleDisplay.stage(3, 4, 3, false))
                .containsEntry("lifecycle_stage", "REPAIRING");
        assertThat(OpsLifecycleDisplay.stage(3, 3, 3, false))
                .containsEntry("lifecycle_stage", "AWAITING_APPROVAL");
        assertThat(OpsLifecycleDisplay.stage(3, 7, 3, false))
                .containsEntry("lifecycle_stage", "RESOLVED");
        assertThat(OpsLifecycleDisplay.stage(3, 8, 3, false))
                .containsEntry("lifecycle_stage", "AWAITING_HUMAN");
    }

    @Test
    @DisplayName("无计划时按最新 run 与事件状态兜底，最后落待诊断")
    void runAndIncidentFallbacks() {
        assertThat(OpsLifecycleDisplay.stage(1, null, 1, false))
                .containsEntry("lifecycle_stage", "DIAGNOSING");
        assertThat(OpsLifecycleDisplay.stage(1, null, 4, false))
                .containsEntry("lifecycle_stage", "AWAITING_HUMAN");
        assertThat(OpsLifecycleDisplay.stage(1, null, 7, false))
                .containsEntry("lifecycle_stage", "AWAITING_HUMAN");
        assertThat(OpsLifecycleDisplay.stage(2, null, 3, false))
                .containsEntry("lifecycle_stage", "AWAITING_APPROVAL");
        assertThat(OpsLifecycleDisplay.stage(2, null, 7, false))
                .containsEntry("lifecycle_stage", "AWAITING_HUMAN");
        assertThat(OpsLifecycleDisplay.stage(2, null, null, false))
                .containsEntry("lifecycle_stage", "DIAGNOSING");
        assertThat(OpsLifecycleDisplay.stage(5, null, null, false))
                .containsEntry("lifecycle_stage", "AWAITING_HUMAN");
        assertThat(OpsLifecycleDisplay.stage(1, null, null, false))
                .containsEntry("lifecycle_stage", "PENDING_DIAGNOSIS");
    }

    @Test
    @DisplayName("事件状态 7 误报：阶段走 RESOLVED，但标签显式区分「误报」（09 §3.4）")
    void falsePositiveStatusGetsFalsePositiveLabel() {
        assertThat(OpsLifecycleDisplay.stage(7, null, null, false))
                .containsEntry("lifecycle_stage", "RESOLVED")
                .containsEntry("lifecycle_stage_label", "误报");
    }
}
