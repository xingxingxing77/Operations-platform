package com.dev.mall.ops;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MO-WRAP-R6③：机器投影 {@code docs/api/ops-api.yaml} 里的**状态字典**必须与真源一致（无容器）。
 *
 * <p>起因（2026-10-20 核到字段级）：{@code ops-api.yaml:252} 的 PlanSummary 写的是 **9 态**
 * 「…7 RESOLVED / 8 REJECTED / 9 STALE」，而真源 {@code Plan1/03:121}（DDL 注释）与
 * {@code OpsRepairGateway} 常量、前端 {@code OPS_PLAN_STATUS_TEXT} 都是 **11 态**
 * 「8 FAILED / 9 ESCALATED / 10 STALE / 11 REJECTED」⇒ **编号错位**（把 FAILED 念成 REJECTED、
 * ESCALATED 念成 STALE，真 STALE/REJECTED 投影里根本没有）。
 *
 * <p>本类把三张状态字典（计划 11 态 / 执行 6 态 / 事件 7 态）逐格钉住 ⇒ 谁再改歪一处立刻红。
 * ⛔ 真源是 {@code Plan1/03 §4.3} 与 {@code OpsRepairGateway} 常量，⛔ 不许反过来按投影改真源。
 */
class OpsApiStatusDictTest {

    private static final Pattern PAIR = Pattern.compile("(\\d+)\\s+([A-Z_]+)");

    private static Path opsApi() {
        Path here = Paths.get("").toAbsolutePath().normalize();
        for (Path candidate : List.of(here.resolve("../docs/api/ops-api.yaml").normalize(),
                here.resolve("docs/api/ops-api.yaml"))) {
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到 docs/api/ops-api.yaml（cwd=" + here + "）");
    }

    /** 从某行 description 里抽出「编号 → 状态名」对。 */
    private static Map<Integer, String> dictOf(String line) {
        Map<Integer, String> dict = new LinkedHashMap<>();
        Matcher m = PAIR.matcher(line);
        while (m.find()) {
            dict.put(Integer.valueOf(m.group(1)), m.group(2));
        }
        return dict;
    }

    private static String lineContaining(String marker) throws Exception {
        String text = Files.readString(opsApi(), StandardCharsets.UTF_8);
        for (String line : text.split("\\R")) {
            if (line.contains(marker)) {
                return line;
            }
        }
        throw new AssertionError("投影里找不到含「" + marker + "」的那一行");
    }

    @Test
    void planStatusDictMatchesSourceOfTruth() throws Exception {
        Map<Integer, String> expected = new LinkedHashMap<>();
        expected.put(1, "PLAN_READY");
        expected.put(2, "PRECHECKED");
        expected.put(3, "AWAITING_APPROVAL");
        expected.put(4, "APPROVED");
        expected.put(5, "EXECUTING");
        expected.put(6, "VERIFYING");
        expected.put(7, "RESOLVED");
        expected.put(8, "FAILED");
        expected.put(9, "ESCALATED");
        expected.put(10, "STALE");
        expected.put(11, "REJECTED");

        Map<Integer, String> actual = dictOf(lineContaining("1 PLAN_READY"));
        assertThat(actual)
                .as("PlanSummary.status 必须是 11 态且与 Plan1/03 §4.3 逐格同编号"
                        + "（⛔ 9 态那版把 FAILED/ESCALATED/STALE/REJECTED 全写歪了）")
                .containsExactlyInAnyOrderEntriesOf(expected);
    }

    @Test
    void executionStatusDictMatchesSourceOfTruth() throws Exception {
        Map<Integer, String> expected = new LinkedHashMap<>();
        expected.put(1, "EXECUTING");
        expected.put(2, "VERIFYING");
        expected.put(3, "RECOVERING");
        expected.put(4, "VERIFIED");
        expected.put(5, "FAILED");
        expected.put(6, "ESCALATED");

        assertThat(dictOf(lineContaining("1 EXECUTING")))
                .as("ExecutionSummary.status 六态（含 RECOVERING —— 恢复扫描要重领它）")
                .containsExactlyInAnyOrderEntriesOf(expected);
    }

    @Test
    void incidentStatusDictMatchesSourceOfTruth() throws Exception {
        Map<Integer, String> expected = new LinkedHashMap<>();
        expected.put(1, "OPEN");
        expected.put(2, "IN_PROGRESS");
        expected.put(3, "WAITING_REPAIR");
        expected.put(4, "RESOLVED");
        expected.put(5, "ESCALATED");
        expected.put(6, "CLOSED");
        expected.put(7, "FALSE_POSITIVE");

        assertThat(dictOf(lineContaining("1 OPEN")))
                .as("Incident.status 七态")
                .containsExactlyInAnyOrderEntriesOf(expected);
    }
}
