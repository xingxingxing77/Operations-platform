package com.dev.mall.admin.ops.repair;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code OpsRepairGateway.execute} 三段拆分的结构钉（2026-11-01 批⑥，源码现读，零容器）。
 *
 * <p>历史病：execute 一个方法 290 行（守卫 + 短事务受理 + 事务外派发 + 验证收尾全在一处），
 * 安全路径的评审/改动成本极高。拆分后 execute 只做编排；本钉从源码现读断言「编排层干净」，
 * 防止后续把 SQL/派发/验证细节再塞回编排层（变异 = 回到拆分前 ⇒ 本钉红）。
 */
class OpsGatewayExecuteShapeTest {

    private static String gatewaySource() {
        Path here = Paths.get("").toAbsolutePath().normalize();
        for (Path candidate : List.of(here.resolve("src/main/java/com/dev/mall/admin/ops/repair/OpsRepairGateway.java"),
                here.resolve("../mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairGateway.java"))) {
            if (Files.exists(candidate)) {
                try {
                    return Files.readString(candidate);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        throw new IllegalStateException("找不到 OpsRepairGateway.java（cwd=" + here + "）");
    }

    /** 取方法体文本（花括号深度配对，从签名行到收口行）。 */
    private static String methodBody(String src, String signaturePrefix) {
        Matcher m = Pattern.compile("^    (?:public|private|static).*" + Pattern.quote(signaturePrefix),
                Pattern.MULTILINE).matcher(src);
        assertThat(m.find()).as("找不到方法：%s", signaturePrefix).isTrue();
        int start = m.start();
        int depth = 0;
        int i = src.indexOf('{', m.end());
        int j = i;
        for (; j < src.length(); j++) {
            char ch = src.charAt(j);
            if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    break;
                }
            }
        }
        return src.substring(start, j + 1);
    }

    @Test
    void execute_is_an_orchestrator_over_three_phases() {
        String src = gatewaySource();
        String execute = methodBody(src, "Outcome execute(long planId");
        // 编排层只做三段调用 + GuardStop 收口；⛔ 直接出现执行细节
        assertThat(execute).contains("authorizeAndAccept(")
                .contains("dispatchExternal(")
                .contains("finalizeWithVerification(")
                .contains("catch (GuardStop stop)");
        assertThat(execute).doesNotContain("insertExecution(")
                .doesNotContain("moveExecution(")
                .doesNotContain("executors.get(")
                .doesNotContain("verifier.verifyForAction(")
                .doesNotContain("callTransition(");
        // 三段各就各位
        assertThat(methodBody(src, "ExecContext authorizeAndAccept(")).contains("insertExecution(");
        assertThat(methodBody(src, "Map<String, Object> dispatchExternal(")).contains("executors.get(");
        assertThat(methodBody(src, "Outcome finalizeWithVerification(")).contains("verifier.verifyForAction(");
    }
}
