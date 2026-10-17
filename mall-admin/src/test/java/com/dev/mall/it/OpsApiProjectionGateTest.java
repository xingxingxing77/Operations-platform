package com.dev.mall.it;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * MO-D104-{@code WO-6}：投影生成物门禁（**无容器**，跑在默认门禁 {@code mvn -o test} 里）。
 *
 * <p>两道判据：
 * <ol>
 *   <li><b>生成物与提交内容 diff 为空</b>：{@link OpsApiProjectionGenerator} 现生成一份 vs 仓库里
 *       {@code docs/api/ops-api.paths.generated.txt} 的逐字节相等 ⇒ 控制器改了而投影没重生成 = 门禁红；</li>
 *   <li><b>yaml 的 path 集合 = 代码的 mapping 集合</b>（双向）：{@code ops-api.yaml} 少写/多写一条 path 都红
 *       —— 修掉 WO-6 点名的 policy 缺 path、audit-logs 标 planned 那类「漂了零报警」。</li>
 * </ol>
 *
 * <p>首次运行若快照不存在 ⇒ 自动生成并**红**（提示 review）；review 后重跑即绿。
 */
class OpsApiProjectionGateTest {

    private static final Pattern PATH_KEY = Pattern.compile("^  (/ops[^:]*):\\s*$");
    private static final Pattern METHOD_KEY = Pattern.compile("^    (get|post|put|delete|patch):\\s*$");

    @Test
    void generatedSnapshotMatchesCommitted() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        Path snapshot = OpsApiProjectionGenerator.generatedFile(root);
        String fresh = OpsApiProjectionGenerator.generate(root);
        if (!Files.exists(snapshot)) {
            Files.writeString(snapshot, fresh, StandardCharsets.UTF_8);
            fail("生成物快照不存在，已生成：" + snapshot + "；请 review 后重跑门禁");
        }
        assertThat(Files.readString(snapshot, StandardCharsets.UTF_8))
                .as("生成物与提交内容 diff 必须为空（改了控制器就跑一次门禁重生成）")
                .isEqualTo(fresh);
    }

    @Test
    void yamlPathsMatchControllerMappings() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        List<String> code = OpsApiProjectionGenerator.mappings(root);
        Set<String> yaml = yamlMappings(root.resolve("docs/api/ops-api.yaml"));

        assertThat(yaml).as("yaml 里声明/缺失的 path 必须与控制器逐条相等（双向）")
                .containsExactlyInAnyOrderElementsOf(code);
    }

    private static Set<String> yamlMappings(Path yaml) throws Exception {
        Set<String> out = new LinkedHashSet<>();
        String current = null;
        for (String line : Files.readAllLines(yaml, StandardCharsets.UTF_8)) {
            Matcher pm = PATH_KEY.matcher(line);
            if (pm.matches()) {
                current = pm.group(1);
                continue;
            }
            Matcher mm = METHOD_KEY.matcher(line);
            if (mm.matches() && current != null) {
                out.add(mm.group(1).toUpperCase() + " " + current);
            }
        }
        return out;
    }
}
