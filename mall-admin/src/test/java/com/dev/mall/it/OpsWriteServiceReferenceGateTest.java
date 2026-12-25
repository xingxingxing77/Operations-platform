package com.dev.mall.it;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 写业务类的引用边界闸（不启动容器，属默认测试 {@code mvn -o test}）。
 *
 * <p>缺陷原形（台账 F3-R06）：权限检查留在接口类后，业务类的写方法是 {@code public}、自身不查权限；
 * 目前主代码里只有对应接口类调用，但这是约定，不是结构保证。以后别的 Bean 注入业务类就能绕过资源位校验。
 *
 * <p>本闸钉住「只允许接口类调用」这一条：在 {@code mall-admin/src/main/java} 里，三个有写方法的业务类
 * 只能出现在自己的文件和对应接口类里；注释里的名字不算引用（Javadoc 里常提旧类名）。
 *
 * <p>边界：这是源码级检查，证明的是「调用关系没有第二处」，不证明接口类在调用前一定查了权限；
 * 后者由 {@link OpsWriteEndpointPermissionGateTest} 的 {@code granted(} 内联检查兜住。
 */
class OpsWriteServiceReferenceGateTest {

    private static final String MAIN = "mall-admin/src/main/java";

    /** 写业务类 → 唯一允许引用它的接口类（相对仓库根的路径）。 */
    private static final Map<String, String> ALLOWED = Map.of(
            "OpsDiagnosisService", "mall-admin/src/main/java/com/dev/mall/admin/ops/diagnosis/OpsDiagnosisController.java",
            "OpsIncidentService", "mall-admin/src/main/java/com/dev/mall/admin/ops/incident/OpsIncidentController.java",
            "OpsRepairPlanService", "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairPlanController.java");

    private static final Map<String, String> SERVICE_FILES = Map.of(
            "OpsDiagnosisService", "mall-admin/src/main/java/com/dev/mall/admin/ops/diagnosis/OpsDiagnosisService.java",
            "OpsIncidentService", "mall-admin/src/main/java/com/dev/mall/admin/ops/incident/OpsIncidentService.java",
            "OpsRepairPlanService", "mall-admin/src/main/java/com/dev/mall/admin/ops/repair/OpsRepairPlanService.java");



    /** 去掉块注释与行注释；注释里的类名不算调用。 */
    private static final Pattern COMMENTS = Pattern.compile("/\\*.*?\\*/|//[^\\n]*", Pattern.DOTALL);

    @Test
    void writeServicesAreReferencedOnlyByTheirControllers() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        List<Path> sources;
        try (var stream = Files.walk(root.resolve(MAIN))) {
            sources = stream.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
        assertThat(sources.size()).as("扫描面太小 ⇒ 路径解析不对，这条绿不算证据").isGreaterThan(200);

        List<String> bad = new ArrayList<>();
        for (Map.Entry<String, String> e : ALLOWED.entrySet()) {
            String service = e.getKey();
            Path serviceFile = root.resolve(SERVICE_FILES.get(service));
            assertThat(serviceFile).as("业务类文件不存在：%s", service).exists();
            for (Path p : sources) {
                if (p.equals(serviceFile)) {
                    continue;
                }
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (references(stripComments(Files.readString(p, StandardCharsets.UTF_8)), service)
                        && !rel.equals(e.getValue())) {
                    bad.add(service + " 被 " + rel + " 引用");
                }
            }
        }
        assertThat(bad)
                .as("写业务类只能被对应接口类引用；其它 Bean 注入它就能绕过资源位校验（F3-R06）")
                .isEmpty();
    }

    /** 阳性对照：代码里的引用必须被抓到，只在注释里的名字不算。 */
    @Test
    void detectorHasTeethOnSyntheticFixture() {
        String code = "class Probe { private OpsIncidentService incidentService; void run() { incidentService.report(null, \"x\"); } }";
        assertThat(references(stripComments(code), "OpsIncidentService"))
                .as("代码里引用业务类 ⇒ 判定函数必须报出来，否则零命中等同没测")
                .isTrue();

        String commentOnly = "/* OpsIncidentService 只在注释里 */ class Probe { }";
        assertThat(references(stripComments(commentOnly), "OpsIncidentService"))
                .as("注释里的名字不算引用，否则 Javadoc 会被当违规")
                .isFalse();
    }

    private static boolean references(String codeWithoutComments, String service) {
        return codeWithoutComments.contains(service);
    }

    private static String stripComments(String text) {
        return COMMENTS.matcher(text).replaceAll("");
    }
}
