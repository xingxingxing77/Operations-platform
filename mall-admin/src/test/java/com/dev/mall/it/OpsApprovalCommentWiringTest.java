package com.dev.mall.it;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * 接线测试：审批计划批准成功后，必须真的调用 persistApprovalComment 把审批说明写进审计。
 *
 * <p>为什么要单独测这一条：{@code OpsRepairPlanAuthStatusTest} 测的是 {@code persistApprovalComment}
 * 本身的行为（写什么内容、空串不写），但"批准成功后有没有人调用它"是另一件事。
 * 如果不单独覆盖，删掉那行调用，前面那几项测试仍然全部通过。
 *
 * <p>覆盖范围：本测试只读源码确认这行调用存在，不连数据库，所以不能证明审计行真的写进了库
 * （那需要启动容器并走完整 challenged→approved 链路，见 {@code OpsApprovalChainIT}）。
 */
class OpsApprovalCommentWiringTest {

    @Test
    void approvedPathCallsPersistApprovalComment() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        String src = Files.readString(root.resolve(
                "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairPlanService.java"),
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
