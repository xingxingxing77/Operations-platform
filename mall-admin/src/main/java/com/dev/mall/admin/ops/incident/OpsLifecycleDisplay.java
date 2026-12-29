package com.dev.mall.admin.ops.incident;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 异常事件生命周期九态派生（单一真值表见 {@code 方案/MallOps-Agent架构重构/08-接口与数据契约.md} §2.2）。
 *
 * <p>纯函数，不连库、不读时钟、不抛异常：输入事件状态、最新修复计划状态、最新普通诊断运行状态与
 * 案件归档位，先命中先返回。前端 {@code opsLifecycle.ts} 与这里同表，后端字段缺失时由前端兜底推导。
 */
public final class OpsLifecycleDisplay {

    private OpsLifecycleDisplay() {
    }

    /**
     * 计算生命周期阶段。入参均允许 null（旧行/无计划/无诊断）；{@code needs_human/triage_status}
     * 作为额外入参由 AG-P4 增加，AG-P1 只接前四个输入。
     *
     * @return {@code {lifecycle_stage, lifecycle_stage_label}}，恒有中文标签
     */
    public static Map<String, Object> stage(Integer status, Integer planStatus,
                                            Integer latestRunStatus, boolean archived) {
        String code;
        String label;
        if (archived) {
            code = "ARCHIVED";
            label = "已归档";
        } else if (status != null && status == 6) {
            code = "CLOSED";
            label = "已关闭";
        } else if ((status != null && (status == 4 || status == 7))
                || (planStatus != null && planStatus == 7)) {
            code = "RESOLVED";
            // 误报是终态但不是「已解决」：按 09 §3.4 在标签里显式区分
            label = status != null && status == 7 ? "误报" : "已解决";
        } else if (planStatus != null && planStatus == 6) {
            code = "VERIFYING";
            label = "验证中";
        } else if (planStatus != null && (planStatus == 4 || planStatus == 5)) {
            code = "REPAIRING";
            label = "修复执行中";
        } else if ((planStatus != null && (planStatus == 1 || planStatus == 2 || planStatus == 3))
                || (planStatus == null && latestRunStatus != null && latestRunStatus == 3)) {
            code = "AWAITING_APPROVAL";
            label = "结论待审批";
        } else if ((planStatus != null && (planStatus == 8 || planStatus == 9 || planStatus == 10 || planStatus == 11))
                || (latestRunStatus != null && (latestRunStatus == 4 || latestRunStatus == 5 || latestRunStatus == 7))
                || (status != null && (status == 3 || status == 5))) {
            code = "AWAITING_HUMAN";
            label = "待人工处理";
        } else if ((latestRunStatus != null && (latestRunStatus == 1 || latestRunStatus == 2 || latestRunStatus == 6))
                || (status != null && status == 2 && latestRunStatus == null)) {
            code = "DIAGNOSING";
            label = "诊断中";
        } else {
            code = "PENDING_DIAGNOSIS";
            label = "待诊断";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lifecycle_stage", code);
        out.put("lifecycle_stage_label", label);
        return out;
    }

    /**
     * 给事件行就地写入 {@code lifecycle_stage}/{@code lifecycle_stage_label}。
     * 读 {@code status}/{@code plan_status}/{@code latest_run_status}/{@code archived}。
     */
    public static void decorate(Map<String, Object> row) {
        if (row == null) {
            return;
        }
        Map<String, Object> stage = stage(
                asIntNullable(row.get("status")),
                asIntNullable(row.get("plan_status")),
                asIntNullable(row.get("latest_run_status")),
                Boolean.TRUE.equals(row.get("archived")));
        row.put("lifecycle_stage", stage.get("lifecycle_stage"));
        row.put("lifecycle_stage_label", stage.get("lifecycle_stage_label"));
    }

    private static Integer asIntNullable(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof String) {
            try {
                return Integer.parseInt((String) value);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
