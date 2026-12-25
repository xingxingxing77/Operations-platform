package com.dev.mall.it;

import com.dev.mall.admin.ops.workflow.OpsWorkflowController;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 两条不依赖容器的静态检查（在默认单元测试 {@code mvn -o test} 中运行）。
 *
 * <ul>
 *   <li><b>异常原文不许进响应</b>：ops 控制器与拆出的业务/数据库层，失败分支原先可能把 {@code e.getMessage()}
 *       直接拼进响应体，表名、列名、SQL 片段会随 500 一起返回给前端。现在只返回稳定错误码，原文写服务端日志。</li>
 *   <li><b>工作流代理接口必须有开关</b>：{@code OpsWorkflowController} 原先缺
 *       {@code @ConditionalOnProperty(mall.ops.enabled=true)}，运维面关闭时仍留下三个会去调用 mall-ai 的接口。</li>
 * </ul>
 *
 * <p>本类只证明源码里没有那种写法，不证明运行时响应体；运行时的形状由 {@code OpsWorkflowProxyIT} 覆盖。
 *
 * <p>扫描范围刻意不含 {@code OpsRepairGateway}：那里的 {@code envelope.put("message", e.getMessage())}
 * 返回的是 {@code ApiException} 的提示语（portal 业务校验的拒绝原因，属于接口契约内容），与内部异常原文不是一类。
 */
class OpsErrorLeakGateTest {

    private static final List<String> CONTROLLERS = List.of(
            "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairPlanController.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/incident/OpsIncidentController.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/diagnosis/OpsDiagnosisController.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/observability/OpsDashboardController.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairDryRunController.java",
            // F-P3-1~F-P3-4 起：方法体搬进业务层与数据库层，异常原文最可能出现在这里
            "mall-admin/src/main/java/com/dev/mall/admin/ops/observability/OpsObservabilityService.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/observability/OpsObservabilityRepository.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/observability/OpsDashboardService.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/observability/OpsDashboardRepository.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/diagnosis/OpsDiagnosisService.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/diagnosis/OpsDiagnosisRepository.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/incident/OpsIncidentService.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/incident/OpsIncidentRepository.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairDryRunService.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairDryRunRepository.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairPlanService.java",
            "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairPlanRepository.java");

    /** 正向对照：这段「坏写法」必须被同一个判定函数抓到，否则后面的零命中断言等于没测。 */
    private static final String BAD_SAMPLE =
            "            return CommonResult.failed(\"READ_FAILED：\" + e.getMessage());";

    @Test
    void leakDetectorCatchesTheBadShape() {
        assertThat(leakingLines(BAD_SAMPLE))
                .as("判定函数抓不到坏样本 ⇒ 后面那条零命中等于没测")
                .hasSize(1);
        assertThat(leakingLines("            LOGGER.error(\"READ_FAILED\", e);"))
                .as("日志里用异常对象是允许的（那是落盘不是回前端）")
                .isEmpty();
    }

    @Test
    void opsControllersDoNotPutExceptionTextIntoResponse() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        List<String> hits = new ArrayList<>();
        for (String rel : CONTROLLERS) {
            hits.add(rel + " ⇒ " + leakingLines(Files.readString(root.resolve(rel), StandardCharsets.UTF_8)));
        }
        assertThat(hits)
                .as("失败分支把异常原文拼进响应（改成稳定码 + LOGGER.error 落原文）：" + hits)
                .allMatch(h -> h.endsWith("⇒ []"));
    }

    @Test
    void workflowControllerIsBehindTheOpsSwitch() {
        ConditionalOnProperty gate = OpsWorkflowController.class.getAnnotation(ConditionalOnProperty.class);
        assertThat(gate).as("OpsWorkflowController 缺 @ConditionalOnProperty(mall.ops.enabled=true)").isNotNull();
        assertThat(gate.name()).contains("mall.ops.enabled");
        assertThat(gate.havingValue()).isEqualTo("true");
    }

    /** 返回"把异常原文拼进响应"的行（响应 = return 之外，`envelope.put("message", …)` 也算）。 */
    private static List<String> leakingLines(String source) {
        List<String> hits = new ArrayList<>();
        for (String line : source.split("\n")) {
            String t = line.trim();
            if (t.startsWith("*") || t.startsWith("//") || t.startsWith("/*")) {
                continue;
            }
            boolean response = t.startsWith("return ") || t.contains("envelope.put(\"message\"") || t.startsWith(".as(");
            if (response && t.contains("e.getMessage()")) {
                hits.add(t);
            }
        }
        return hits;
    }
}
