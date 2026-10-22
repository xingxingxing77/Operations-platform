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
 * 运维发布验收「五组硬门」的逐组登记闸（无容器，跑在默认 {@code mvn -o test} 里）。
 *
 * <p>为什么要有这一格：验收要求「五组硬门全部通过」，但此前只能给出一个测试总数
 * 和一张验收条款映射表，没人能回答"哪一组、凭什么、哪几条测试在承担"。而总数本身会随增删漂移，
 * 更说明"一个总数"不能当验收依据 —— 总数涨了不代表每组都覆盖，总数不动也可能是 A 组进 B 组退。
 *
 * <p><b>「五组」的定界</b>：验收范围原本列了六项 ——
 * 评测（mall-ai 的 ops_diagnosis_cases.json 评测集，独立交付物）／失败注入／并发·重复执行／权限绕过／审计检查／四态+迟响应。
 * 其中评测不是 IT 测试、已单独交付，
 * 所以**五组硬门 = 剩下那五项**，不要把评测塞进五组来凑数。
 *
 * <p><b>本闸钉的是"账实一致"，不是"跑过"</b>：它证明表里点名的测试类还在、用例没被删；
 * 真正的"全部通过"证据是当次构建的 surefire 汇总（{@code mvn -o test}）。
 * 两件事都得有 —— 只有汇总数，不知道覆盖哪；只有本闸，不知道真跑没跑。别拿任一头冒充另一头。
 *
 * <p>用例数用 {@code >=} 而不是 {@code ==}：涨了是好事（测试变多），闸只拦删（那才是"仍显示通过、用例却变少"的伪装）。
 * 所以下面 GROUPS 里登记的数字是<b>下限</b>，不要当"现值"读。
 */
class OpsAcceptanceGroupsLedgerTest {

    /** 一组硬门的登记。 */
    private record Group(String name, Set<Integer> decision813, Map<String, Integer> bearers) {
    }

    /**
     * 五组 × 承重测试类（承载该组验收证据的测试类）× 用例数下限。键 = 简单类名
     * （本闸会去各模块的 {@code mall-*&#47;src/test/java&#47;**&#47;} 下找）。加测试不用改这里；删测试就得改
     * （这正是本闸的用途）。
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
                    continue; // 文件找不到时上一条用例已经报过，这里跳过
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
        // 不能从仓根整体遍历：会把 .git/objects 与各模块 target/ 一并扫进去（慢到不可接受）。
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
