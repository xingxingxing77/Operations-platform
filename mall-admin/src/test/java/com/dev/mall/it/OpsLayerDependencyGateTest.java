package com.dev.mall.it;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分层依赖闸（不启动容器，属默认测试 {@code mvn -o test}）：业务层不得反向依赖接口层。
 *
 * <p>缺陷原形（台账 F3-R07）：拆三层时把接口类的静态纯函数留下，业务类跨包调用，
 * 形成 {@code ops → controller} 的包依赖；接口类改名/搬包会牵动业务类。
 * F-P3-FIX-3 已把函数本体搬到 {@link com.dev.mall.admin.ops.common.OpsViewNormals}，接口类只保留同名委托。
 *
 * <p>本闸扫描 {@code mall-admin/src/main/java/com/dev/mall/ops} 下全部 Java 文件：
 * 代码里不得出现 {@code import com.dev.mall.controller.*} 或 {@code OpsXxxController} 类型引用；
 * 注释（Javadoc 里常提旧类名）不算。
 */
class OpsLayerDependencyGateTest {

    private static final Pattern CONTROLLER_IMPORT =
            Pattern.compile("import\\s+com\\.dev\\.mall\\.[\\w.]*Ops[A-Za-z0-9]+Controller;");
    private static final Pattern CONTROLLER_TYPE =
            Pattern.compile("\\bOps[A-Za-z0-9]+Controller\\b");
    private static final Pattern COMMENTS = Pattern.compile("/\\*.*?\\*/|//[^\\n]*", Pattern.DOTALL);
    /** 字符串字面量：logger 名按旧接口类全名是刻意的（F3-R08），不算类型引用。 */
    private static final Pattern STRINGS = Pattern.compile("\"(?:[^\"\\\\]|\\\\.)*\"");

    @Test
    void opsPackageDoesNotReferenceControllers() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        Path dir = root.resolve("mall-admin/src/main/java/com/dev/mall/admin/ops");
        List<Path> files;
        try (var stream = Files.walk(dir)) {
            files = stream.filter(p -> p.toString().endsWith(".java") && !p.getFileName().toString().endsWith("Controller.java")).sorted().toList();
        }
        assertThat(files.size()).as("扫描面太小 ⇒ 路径解析不对，这条绿不算证据").isGreaterThan(10);

        List<String> bad = new ArrayList<>();
        for (Path p : files) {
            String code = sanitize(Files.readString(p, StandardCharsets.UTF_8));
            if (CONTROLLER_IMPORT.matcher(code).find() || CONTROLLER_TYPE.matcher(code).find()) {
                bad.add(root.relativize(p).toString().replace('\\', '/'));
            }
        }
        assertThat(bad)
                .as("业务层不得反向依赖接口层（F3-R07）：把纯函数搬到 com.dev.mall.ops，接口类保留同名委托")
                .isEmpty();
    }

    /** 阳性对照：代码里的 import/类型引用必须报出，注释里的类名不算。 */
    @Test
    void detectorHasTeethOnSyntheticFixture() {
        assertThat(violations("import com.dev.mall.admin.ops.incident.OpsIncidentController;"))
                .as("import 必须被抓到").isNotEmpty();
        assertThat(violations("class Probe { OpsRepairPlanController controller; }"))
                .as("类型引用必须被抓到").isNotEmpty();

        String commentOnly = "/* OpsIncidentController 只在注释里 */ class Probe { }";
        assertThat(violations(sanitize(commentOnly)))
                .as("注释里的类名不算引用，否则 Javadoc 会被当违规").isEmpty();
    }

    private static List<String> violations(String codeWithoutComments) {
        List<String> hits = new ArrayList<>();
        if (CONTROLLER_IMPORT.matcher(codeWithoutComments).find()) {
            hits.add("controller import");
        }
        if (CONTROLLER_TYPE.matcher(codeWithoutComments).find()) {
            hits.add("controller type");
        }
        return hits;
    }

    private static String sanitize(String text) {
        return STRINGS.matcher(COMMENTS.matcher(text).replaceAll("")).replaceAll("\"\"");
    }
}
