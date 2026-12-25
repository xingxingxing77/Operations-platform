package com.dev.mall.it;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 多步写事务的连接边界闸（不启动容器，属默认测试 {@code mvn -o test}）。
 *
 * <p>缺陷原形（台账 F3-R02）：报障、关单、诊断三个写方法都是「多条写入同一个连接、同一个提交点」，
 * 目前只靠读代码保证；以后有人在方法里另开一条连接，现有连库测试仍会全绿，事务边界会被悄悄破坏。
 *
 * <p>本闸钉住三件事：① 三个方法各自只有一处 {@code dataSource.getConnection()}；② 方法里恰好一次
 * {@code commit()}、至少一次 {@code rollback()}；③ 三个数据库类都不持有 {@code DataSource}（连接只能由业务类给）。
 *
 * <p>边界：这是结构检查，证明的是「没有第二处开连接、数据库类拿不到数据源」，不替代连库用例对
 * 提交/回滚后果的验证（那由 {@code OpsIncidentWriteIT} / {@code OpsIncidentCloseIT} / {@code OpsDiagnosisIT} 覆盖）。
 */
class OpsWriteConnectionBoundaryTest {

    private static final String ADMIN = "mall-admin/src/main/java/com/dev/mall/admin";

    private static final Map<String, List<String>> WRITE_METHODS = new LinkedHashMap<>();

    static {
        // 三个「多条写入同一提交点」的方法；note 只有一条写入，不在本闸范围。
        WRITE_METHODS.put("OpsIncidentService", List.of("report", "close"));
        WRITE_METHODS.put("OpsDiagnosisService", List.of("diagnose"));
    }

    private static final List<String> REPOSITORIES = List.of(
            "OpsDiagnosisRepository", "OpsIncidentRepository", "OpsRepairPlanRepository");

    private static final Pattern COMMENTS = Pattern.compile("/\\*.*?\\*/|//[^\\n]*", Pattern.DOTALL);

    @Test
    void transactionalWriteMethodsOpenExactlyOneConnection() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        List<String> bad = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : WRITE_METHODS.entrySet()) {
            String source = stripComments(Files.readString(
                    findClass(root, e.getKey()), StandardCharsets.UTF_8));
            for (String method : e.getValue()) {
                String body = methodBody(source, method);
                assertThat(body).as("找不到 %s#%s 的方法体（锚点过期，先量清楚新形状）", e.getKey(), method)
                        .isNotBlank();
                int connections = count(body, "dataSource.getConnection()");
                int commits = count(body, ".commit()");
                int rollbacks = count(body, ".rollback()");
                if (connections != 1) {
                    bad.add(e.getKey() + "#" + method + " 开了 " + connections + " 条连接（应为 1）");
                }
                if (commits != 1) {
                    bad.add(e.getKey() + "#" + method + " 提交 " + commits + " 次（应为 1）");
                }
                if (rollbacks < 1) {
                    bad.add(e.getKey() + "#" + method + " 没有回滚分支");
                }
            }
        }
        assertThat(bad)
                .as("三个多步写方法必须各自只用一条连接、一个提交点、保留回滚（F3-R02）")
                .isEmpty();
    }

    @Test
    void repositoriesDoNotHoldDataSource() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        for (String repository : REPOSITORIES) {
            String source = stripComments(Files.readString(
                    findClass(root, repository), StandardCharsets.UTF_8));
            assertThat(source)
                    .as("%s 不得持有 DataSource：连接的开与关只能由业务类管，否则事务边界可被绕开", repository)
                    .doesNotContain("DataSource");
        }
    }

    /** 按类名在 admin 源码树里找唯一文件：目录已按业务域拆开，不写死单一路径。 */
    private static java.nio.file.Path findClass(Path root, String className) throws Exception {
        java.nio.file.Path base = root.resolve(ADMIN);
        List<java.nio.file.Path> hits = new ArrayList<>();
        try (var stream = Files.walk(base)) {
            stream.filter(p -> p.getFileName().toString().equals(className + ".java")).forEach(hits::add);
        }
        assertThat(hits).as("类 %s 在 %s 下必须恰好命中 1 个源码文件", className, ADMIN).hasSize(1);
        return hits.get(0);
    }

    /** 阳性对照：数连接和截方法体两把刀都必须对合成样本有牙。 */
    @Test
    void detectorHasTeethOnSyntheticFixture() {
        String one = "public void run() { try (Connection c = dataSource.getConnection()) { c.commit(); } }";
        assertThat(count(one, "dataSource.getConnection()")).as("一条连接要数成 1").isEqualTo(1);

        String two = "public void run() { Connection a = dataSource.getConnection();"
                + " Connection b = dataSource.getConnection(); }";
        assertThat(count(two, "dataSource.getConnection()"))
                .as("另开一条连接必须数成 2，否则本闸抓不到 F3-R02 的复发")
                .isEqualTo(2);

        assertThat(methodBody(one, "run")).as("方法体截取要能命中").contains("dataSource.getConnection()");
        assertThat(methodBody(one, "absent")).as("不存在的方法返回空串").isEmpty();
    }

    /** 从源码里截出指定方法的方法体（含花括号）；找不到返回空串。 */
    private static String methodBody(String source, String method) {
        Matcher m = Pattern.compile("public\\s+[^;{}]*\\b" + Pattern.quote(method) + "\\s*\\(")
                .matcher(source);
        if (!m.find()) {
            return "";
        }
        int brace = source.indexOf('{', m.end());
        if (brace < 0) {
            return "";
        }
        int depth = 0;
        for (int i = brace; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return source.substring(brace, i + 1);
                }
            }
        }
        return "";
    }

    private static int count(String text, String needle) {
        int n = 0;
        int i = 0;
        while ((i = text.indexOf(needle, i)) >= 0) {
            n++;
            i += needle.length();
        }
        return n;
    }

    private static String stripComments(String text) {
        return COMMENTS.matcher(text).replaceAll("");
    }
}
