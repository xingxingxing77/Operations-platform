package com.dev.mall.it;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R6 · 台账/文档三枚 P3 的**无容器**判据（B-14 审计 phase 文法 / B-15 恢复扫描启动日志）。
 *
 * <p>为什么是源码闸：这两枚缺陷的落点都不改变接口行为（改的是一条审计幂等键的 phase 字面与一行启动日志），
 * 用容器跑一遍也读不出「字面在不在文法里」。⚠️ 这类闸只证"写法在"，⛔ 不冒充 live 读数；
 * 每一条都配了**正整数守卫**（先证扫到了东西），因为"空匹配全绿"是本仓踩过的恒真形状。
 *
 * <p>文法真源 = `03-数据库设计文档.md` §3.6 与 `document/sql/upgrade-ops-tables.sql` 的
 * `event_key` 列注释，两处必须同值（第二格判据守这一条）。
 */
class OpsAuditPhaseGrammarTest {

    /** 执行链文法：`exec:{execution_id}:{phase}:{fence}`，phase 只能取这五枚（R6 起补 `pending`） */
    private static final Set<String> PHASES =
            Set.of("attempt", "success", "failure", "recovery", "pending");

    private static final String GATEWAY =
            "mall-admin/src/main/java/com/dev/mall/component/OpsRepairGateway.java";
    private static final String SCHEMA_SCRIPT = "document/sql/upgrade-ops-tables.sql";
    private static final String DESIGN_DOC = "Plan1/03-数据库设计文档.md";

    private static Path require(String relative) {
        for (Path candidate : List.of(Path.of(relative), Path.of("..").resolve(relative).normalize())) {
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        throw new AssertionError("找不到 " + relative + "（cwd=" + Path.of(".").toAbsolutePath() + "）");
    }

    private static String raw(String relative) throws Exception {
        return Files.readString(require(relative), StandardCharsets.UTF_8);
    }

    /** 去掉 `//` 行注释与块注释 —— 注释里的旧写法/反例说明不许把闸弄成恒真（R1 刀 C 的教训）。 */
    private static String stripComments(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean inBlock = false;
        for (String line : text.split("\n", -1)) {
            String trimmed = line.trim();
            if (inBlock) {
                if (!trimmed.contains("*/")) {
                    out.append('\n');
                    continue;
                }
                inBlock = false;
            }
            if (trimmed.startsWith("//") || trimmed.startsWith("*")) {
                out.append('\n');
                continue;
            }
            if (trimmed.startsWith("/*")) {
                if (!trimmed.contains("*/")) {
                    inBlock = true;
                }
                out.append('\n');
                continue;
            }
            int idx = line.indexOf("//");
            out.append(idx >= 0 ? line.substring(0, idx) : line).append('\n');
        }
        return out.toString();
    }

    @Test
    void execAuditPhaseLiteralsStayInTheDocumentedGrammar() throws Exception {
        String src = stripComments(raw(GATEWAY));
        // 形状：`"exec:" + executionId + ":<phase>:`（三目那枚 success/failure 单独判，见下方）
        Pattern p = Pattern.compile("\"exec:\" \\+ executionId \\+ \":([a-zA-Z]+):");
        Matcher m = p.matcher(src);
        Set<String> found = new TreeSet<>();
        int matches = 0;
        while (m.find()) {
            found.add(m.group(1));
            matches++;
        }
        // 🔴 正整数守卫：扫不到就说明锚点过期（或者拼接写法被重构成常量），⛔ 空集当"全合规"
        //    （总数按 5 记：attempt×1 + pending×2 + recovery×2；去重后 3 种，success/failure 由三目那一行承载）
        assertThat(matches).as("扫到的 exec 幂等键条数（0 = 本闸已失效，不是合规）")
                .isGreaterThanOrEqualTo(5);
        assertThat(found)
                .as("exec 审计幂等键的 phase 必须落在文法内（文法 = " + PHASES + "）")
                .isSubsetOf(PHASES);
        assertThat(found)
                .as("三枚语义各出现一次以上：受理 attempt / 等排空 pending / 领取 recovery")
                .contains("attempt", "pending", "recovery");
        assertThat(src)
                .as("终局收口那行用三目拼 success/failure —— 两枚也必须在文法内")
                .contains("? \"success\" : \"failure\"");
        assertThat(src)
                .as("旧写法 `async` 不在文法内（B-14 的原形状）")
                .doesNotContain(":async:");
    }

    @Test
    void pendingPhaseIsDocumentedInBothSourcesOfTruth() throws Exception {
        String expected = "phase ∈ attempt | success | failure | recovery | pending";
        assertThat(raw(SCHEMA_SCRIPT))
                .as("SQL 脚本的 event_key 注释必须登记 pending（否则新起 IT 容器的库注释就是旧的）")
                .contains(expected);
        // `Plan1/03` 在本仓**未被跟踪**（`git status` 读作 `??`，与本批改动无关）⇒ 判据按"存在则必须同值"：
        // ⛔ 让一条已跟踪的测试依赖一枚未跟踪文件（换一台机器 clone 会直接红）。
        for (Path candidate : List.of(Path.of(DESIGN_DOC), Path.of("..").resolve(DESIGN_DOC).normalize())) {
            if (!Files.isRegularFile(candidate)) {
                continue;
            }
            assertThat(Files.readString(candidate, StandardCharsets.UTF_8))
                    .as("03 设计文档同一句必须同值 —— 两处不同值就等于又开了第二种写法")
                    .contains(expected);
        }
    }

    @Test
    void recoveryScanStartupLogPrintsTheConfiguredInterval() throws Exception {
        String src = stripComments(raw(GATEWAY));
        int head = src.indexOf("public void run(ApplicationArguments args)");
        assertThat(head).as("找不到 run(ApplicationArguments)（锚点过期）").isGreaterThanOrEqualTo(0);
        int end = src.indexOf("private void scanSafely()", head);
        String body = src.substring(head, end < 0 ? src.length() : end);
        assertThat(body)
                .as("启动日志必须打印调度实际用的那一枚（写死数字 ⇒ 日志与真实节奏可以不同）")
                .contains("recoveryScanIntervalSeconds");
        assertThat(body)
                .as("写死 300 会让排障按日志推算的轮询节奏与真实节奏不一致（B-15 的原形状）")
                .doesNotContain("Math.max(30L, 300L)")
                .doesNotContain(" 300)");
        // 单一来源：这枚字段的初始化必须就是调度器读的那个下限函数，且调度器读的是字段本身
        assertThat(src)
                .as("字段初始化 = Math.max(30L, 配置值)")
                .contains("recoveryScanIntervalSeconds = Math.max(30L, recoveryScanSeconds)");
        int schedule = src.indexOf("scheduleWithFixedDelay(this::scanSafely, 0L,");
        assertThat(schedule).as("找不到建调度器的那一行（锚点过期）").isGreaterThanOrEqualTo(0);
        assertThat(src.substring(schedule, Math.min(src.length(), schedule + 200)))
                .as("调度器读字段（⛔ 另算一遍）")
                .contains("recoveryScanIntervalSeconds");
    }

    @Test
    void singleExecutionRecoverIsDocumentedAsTestOnlyEntry() throws Exception {
        String raw = raw(GATEWAY);
        int sig = raw.indexOf("public Outcome recover(long executionId");
        assertThat(sig).as("找不到 recover(long, String, String)").isGreaterThanOrEqualTo(0);
        int docStart = raw.lastIndexOf("/**", sig);
        String doc = docStart < 0 ? "" : raw.substring(docStart, sig);
        assertThat(doc)
                .as("B-15：无生产调用的入口必须写明「仅测试/手工」，否则下一棒会把它接进定时器"
                        + "（它不筛候选 ⇒ 绕过「租约失效才能领」）")
                .contains("手工/测试入口")
                .contains("recoverExpired");
    }
}
