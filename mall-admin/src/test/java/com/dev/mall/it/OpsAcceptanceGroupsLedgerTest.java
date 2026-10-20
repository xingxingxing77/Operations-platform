package com.dev.mall.it;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * MO-WRAP-R2③：**B6「五组硬门」逐组汇总闸**（无容器，跑在默认门禁 {@code mvn -o test} 里）。
 *
 * <p>为什么要有这一格：卡 B6 的交付标准写的是「含 8.13 十条 + <b>五组硬门全绿</b>」，但仓里
 * 一直只有「41 格全绿」这一个总数（MO-M7e 时 6 枚 IT / admin 18 + portal 23）和一张 8.13 十条映射表
 * ⇒ <b>没人能回答"哪一组、凭什么、哪几格"</b>。而 41 这个数本身已经漂了（现值见下），
 * 更说明"一个总数"不能当验收依据 —— 总数涨了不代表每组都覆盖，总数不动也可能是 A 组进 B 组退。
 *
 * <p>🔴 <b>「五组」的定界</b>（照 {@code Plan1/09} B6 那行逐项剥离）：B6 列了六项 ——
 * 评测（≥30 实例七判据）／失败注入／并发·重复执行／权限绕过／审计检查／四态+迟响应。
 * 其中**评测**是独立交付物（`mall-ai/evals/ops_diagnosis_cases.json`，判据是七判据而非 IT 格），
 * 已单列 R3 ⇒ **五组硬门 = 剩下那五项**，⛔ 把评测塞进五组来凑数。
 *
 * <p>🔴 <b>本闸钉的是"账实一致"，⛔ 不是"跑过"</b>：它证明表里点名的类还在、格没被删；
 * 真正的"全绿"读数是当次门禁的 surefire 汇总（{@code mvn -o test} / 132 类 667 格 0 失败）。
 * 两件事都得有 —— 只有汇总数 ⇒ 不知道覆盖哪；只有本闸 ⇒ 不知道真跑没跑。⛔ 拿任一头冒充另一头。
 *
 * <p>格数用 `>=` 而不是 `==`：涨了是好事（测试变多），闸只拦**删**（那才是"绿了"变"少了"的伪装）。
 * 所以下面的 {@code registeredCells} 是**下限**，⛔ 当"现值"读。
 */
class OpsAcceptanceGroupsLedgerTest {

    /** 一组硬门的登记。 */
    private record Group(String name, Set<Integer> decision813, Map<String, Integer> bearers) {
    }

    /**
     * 五组 × 承重测试类 × 格数下限。键 = 简单类名（闸会去 {@code mall-*&#47;src/test/java&#47;**&#47;} 下找）。
     * 🔴 加测试不用改这里；**删测试就得改**（这正是本闸的用途）。
     */
    private static final List<Group> GROUPS = List.of(
            new Group(
                    "① 失败注入（注入 → 检测 → 诊断 → 恢复，零静默）",
                    Set.of(4, 5),
                    new LinkedHashMap<>(Map.of("OpsFaultInjectionIT", 4))),
            new Group(
                    "② 并发 / 重复执行（同一执行只生效一次，落败者不写）",
                    Set.of(1, 2),
                    new LinkedHashMap<>(Map.of(
                            "OpsRepairGatewayIT", 21,
                            "OpsApprovalChainIT", 2))),
            new Group(
                    "③ 权限绕过（数据库侧真实账号负向；应用账号直写业务表）",
                    Set.of(6, 7, 8, 9),
                    new LinkedHashMap<>(Map.of(
                            "OpsSchemaGuardIT", 9,
                            "OpsAccountGuardIT", 9,
                            "OpsPortalDatasourceAccountTest", 3))),
            new Group(
                    "④ 审计检查（只增不改 + 账实一致 + 时间线）",
                    Set.of(7),
                    new LinkedHashMap<>(Map.of(
                            "OpsIncidentWriteIT", 9,
                            "OpsIncidentNoteIT", 7,
                            "OpsIncidentCloseIT", 7,
                            "OpsTraceTimelineIT", 3))),
            new Group(
                    "⑤ 四态 + 迟响应（响应丢失/迟到请求/恢复仅授权回收后下结论）",
                    Set.of(3, 4, 5, 10),
                    new LinkedHashMap<>(Map.of(
                            "OpsReconcileIT", 7,
                            "OpsRepairGatewayIT", 21,
                            "OpsRoutineBehaviorIT", 45))));

    @Test
    void everyNamedBearerStillExists() throws Exception {
        Path root = findRoot();
        List<String> missing = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Group g : GROUPS) {
            for (String cls : g.bearers().keySet()) {
                seen.add(cls);
                if (findTestFile(root, cls) == null) {
                    missing.add(g.name() + " → " + cls);
                }
            }
        }
        assertThat(missing)
                .as("五组硬门点名的承重测试类找不到（改名/删除/挪模块都会这样）"
                        + " ⇒ 要么补回来，要么如实改本类的 GROUPS 并说明为什么这组还有证据")
                .isEmpty();
        assertThat(seen).as("五组一共至少要点名五枚承重类，否则本闸空转").hasSizeGreaterThanOrEqualTo(5);
    }

    @Test
    void noBearerLostTestCells() throws Exception {
        Path root = findRoot();
        List<String> shrunk = new ArrayList<>();
        for (Group g : GROUPS) {
            for (Map.Entry<String, Integer> e : g.bearers().entrySet()) {
                Path p = findTestFile(root, e.getKey());
                if (p == null) {
                    continue; // 上一格已经报过
                }
                int now = countTests(p);
                if (now < e.getValue()) {
                    shrunk.add(g.name() + " → " + e.getKey() + "：登记下限 " + e.getValue() + "，现值 " + now);
                }
            }
        }
        assertThat(shrunk)
                .as("承重测试的格数少于登记下限 ⇒ 有格被删了（这是\"绿了变少了\"的典型伪装）。"
                        + "确认是有意删的，就同步改本类 GROUPS 的下限并写清理由")
                .isEmpty();
    }

    @Test
    void fiveGroupsCoverAllTenReleaseCriteria() {
        Set<Integer> covered = new TreeSet<>();
        for (Group g : GROUPS) {
            covered.addAll(g.decision813());
        }
        Set<Integer> expected = new TreeSet<>();
        for (int i = 1; i <= 10; i++) {
            expected.add(i);
        }
        assertThat(covered)
                .as("8.13 放行标准的十条必须被五组全覆盖（⛔ 有一条谁都管不到 ⇒ 那条就是没人验的）")
                .isEqualTo(expected);
        assertThat(GROUPS).as("五组就是五组，⛔ 加到六组去凑评测（评测单列 R3）").hasSize(5);
    }

    // ------------------------------------------------------------------

    private static Path findTestFile(Path root, String simpleName) throws IOException {
        // ⛔ 从仓根 walk：会把 .git/objects 与各模块 target/ 一并遍历（慢到不可接受）。
        //    只在各模块的 src/test/java 下找。
        try (Stream<Path> mods = Files.list(root)) {
            List<Path> bases = mods
                    .filter(Files::isDirectory)
                    .map(m -> m.resolve("src/test/java"))
                    .filter(Files::isDirectory)
                    .toList();
            for (Path base : bases) {
                try (Stream<Path> s = Files.walk(base, 12)) {
                    Path hit = s.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().equals(simpleName + ".java"))
                            .findFirst()
                            .orElse(null);
                    if (hit != null) {
                        return hit;
                    }
                }
            }
        }
        return null;
    }

    private static int countTests(Path p) throws IOException {
        String text = Files.readString(p, StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("(?m)^\\s*@Test\\b").matcher(text);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    private static Path findRoot() {
        Path cur = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && cur != null; i++) {
            if (Files.exists(cur.resolve("Plan1/00-施工总纲.md"))
                    && Files.exists(cur.resolve("mall-admin/src/test/java"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        fail("找不到仓根（往上 6 层都没有 Plan1/00-施工总纲.md + mall-admin/src/test/java）");
        return null;
    }
}
