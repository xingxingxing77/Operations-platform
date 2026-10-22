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
 * 运维接口投影的一致性检查（不启动容器，属于默认测试 {@code mvn -o test}）。
 *
 * <p>检查两件事：
 * <ol>
 *   <li><b>生成物与提交内容一致</b>：{@link OpsApiProjectionGenerator} 现生成一份，与仓库里
 *       {@code docs/api/ops-api.paths.generated.txt} 的逐字节相等 ⇒ 改了控制器却没重新生成投影就会失败；</li>
 *   <li><b>yaml 声明的 path 集合 = 代码里的 mapping 集合</b>（双向）：{@code ops-api.yaml} 少写或多写一条 path 都会失败
 *       —— 避免接口清单与控制器实现悄悄对不上（例如某条 path 缺失、或标注为待规划却已实现）。</li>
 * </ol>
 *
 * <p>首次运行若快照文件不存在，会自动生成并让测试失败以提示人工确认；确认后重跑即可通过。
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
