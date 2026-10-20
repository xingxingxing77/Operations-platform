package com.dev.mall.it;

import com.dev.mall.controller.OpsWorkflowController;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R2 · 两条**无容器**静态闸（跑在默认门禁 {@code mvn -o test} 里）：
 *
 * <ul>
 *   <li><b>B-12 异常原文不许进响应</b>：{@code /ops} 四枚控制器的失败分支原先把 {@code e.getMessage()}
 *       直接拼进 body ⇒ 表名/列名/SQL 片段随 500 一起回给前端。现在只回稳定码，原文进服务端日志。</li>
 *   <li><b>B-16 工作流代理口必须有门控</b>：{@code OpsWorkflowController} 原先缺
 *       {@code @ConditionalOnProperty(mall.ops.enabled=true)} ⇒ 关着 ops 面却独留三枚会去敲 mall-ai 的口。</li>
 * </ul>
 *
 * <p>⚠️ 本闸只证"源码里没有那种写法"，⛔ 不证运行时响应体（那要起 Spring/MockMvc，形制见
 * {@code OpsWorkflowProxyIT}）；口径如实标在这里，⛔ 拿本闸冒充 live 读数。
 *
 * <p>🔴 扫描面**刻意不含** {@code OpsRepairGateway}：那里 {@code envelope.put("message", e.getMessage())}
 * 是 {@code ApiException}（portal 业务门拒因，属契约内容，R0 起只有这一种进入），与"内部异常原文"不是一类。
 */
class OpsErrorLeakGateTest {

    private static final List<String> CONTROLLERS = List.of(
            "mall-admin/src/main/java/com/dev/mall/controller/OpsRepairPlanController.java",
            "mall-admin/src/main/java/com/dev/mall/controller/OpsIncidentController.java",
            "mall-admin/src/main/java/com/dev/mall/controller/OpsDiagnosisController.java",
            "mall-admin/src/main/java/com/dev/mall/controller/OpsDashboardController.java");

    /** 阳性对照：这条"坏样本"必须被同一个判定函数抓到，否则下面的"零命中"是恒真。 */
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
