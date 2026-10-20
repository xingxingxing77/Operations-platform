package com.dev.mall.it;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * R2 · B-17 的**接线闸**：批准成功后必须真的把审批说明落审计。
 *
 * <p>为什么单独立一格：{@code OpsRepairPlanAuthStatusTest} 钉的是 {@code persistApprovalComment} 本体
 * （写什么行、空串不写），但"批准成功后有没有人调它"是另一件事 —— 不钉这一格，把调用点删掉
 * 前面那几格照样全绿（本仓已有"判据只证函数不证接线"的先例）。
 *
 * <p>口径：本闸只证<b>源码里有这行调用</b>，⛔ 不证真库真有那行审计（那要起容器 + 走完挑战/批准链，
 * 形制见 {@code OpsApprovalChainIT}）；⛔ 拿本闸冒充 live 读数。
 */
class OpsApprovalCommentWiringTest {

    @Test
    void approvedPathCallsPersistApprovalComment() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        String src = Files.readString(root.resolve(
                "mall-admin/src/main/java/com/dev/mall/controller/OpsRepairPlanController.java"),
                StandardCharsets.UTF_8);
        int approved = src.indexOf("if (\"APPROVED\".equals(rc)) {");
        if (approved < 0) {
            fail("approve 的成功分支锚点没了（⛔ 直接删闸：先量清楚新形状）");
        }
        int end = src.indexOf('}', src.indexOf("persistApprovalComment", approved));
        String block = src.substring(approved, end < 0 ? src.length() : end);
        assertThat(block)
                .as("批准成功分支里没有 persistApprovalComment 调用 ⇒ 审批说明又被静默丢弃（B-17 复发）")
                .contains("persistApprovalComment(planId, version, plan, approver, comment)");
    }
}
