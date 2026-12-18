package com.dev.mall.it;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * 运维接口投影的一致性检查（不启动容器，属于默认测试 {@code mvn -o test}）。
 *
 * <p>覆盖三类漂移：
 * <ol>
 *   <li>Java generator 现生成内容与提交快照不一致；</li>
 *   <li>YAML 归属 mall-admin 的操作与 Java controller mapping 不一致；</li>
 *   <li>YAML 结构、owner 或路径计数异常，导致路径被静默漏扫。</li>
 * </ol>
 */
class OpsApiProjectionGateTest {

    private static final Pattern PATH_KEY = Pattern.compile("^  (/[^:]*):\\s*$");
    private static final Pattern PARAM_TOKEN = Pattern.compile("\\{[^}]+}");
    private static final Set<String> HTTP_METHODS =
            Set.of("get", "post", "put", "delete", "patch");
    private static final Set<String> SERVICES = Set.of("mall-admin", "mall-ai");
    private static final List<String> BUSINESS_PREFIXES =
            List.of("/ops/", "/retrieval/", "/analysis/", "/text2sql/");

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
    void yamlAdminPathsMatchControllerMappings() throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        Path yamlFile = root.resolve("docs/api/ops-api.yaml");
        YamlContract contract = readContract(yamlFile);
        List<String> javaMappings = OpsApiProjectionGenerator.mappings(root);

        assertThat(contract.operationCount()).isEqualTo(70);
        assertThat(contract.pathCount()).isEqualTo(68);
        assertThat(contract.ownerCounts().get("mall-admin")).isEqualTo(47);
        assertThat(contract.ownerCounts().get("mall-ai")).isEqualTo(21);
        assertThat(contract.operationCounts().get("mall-admin")).isEqualTo(48);
        assertThat(contract.operationCounts().get("mall-ai")).isEqualTo(22);

        Set<String> normalizedJava = normalizeOperations(javaMappings);
        Set<String> normalizedAi = normalizeOperations(contract.operationsByService("mall-ai"));
        Set<String> overlap = new LinkedHashSet<>(normalizedJava);
        overlap.retainAll(normalizedAi);

        assertThat(overlap).as("Java 代理与 mall-ai 的归属重叠必须恰为 8 个操作")
                .hasSize(8);
        assertThat(uniquePaths(overlap))
                .as("Java 代理与 mall-ai 的归属重叠必须恰为 7 个路径")
                .hasSize(7);

        Set<String> javaAdmin = new LinkedHashSet<>();
        for (String mapping : javaMappings) {
            if (!overlap.contains(normalizeOperation(mapping))) {
                javaAdmin.add(mapping);
            }
        }

        assertThat(javaAdmin).hasSize(48);
        assertThat(uniquePaths(javaAdmin)).hasSize(47);
        assertThat(contract.operationsByService("mall-admin"))
                .as("mall-admin 两侧正式比较必须保留原始 camelCase 参数名并逐字相等")
                .containsExactlyInAnyOrderElementsOf(javaAdmin);
    }

    private static YamlContract readContract(Path yamlFile) throws Exception {
        List<String> lines = Files.readAllLines(yamlFile, StandardCharsets.UTF_8);
        long textualPathKeys = lines.stream().filter(line -> PATH_KEY.matcher(line).matches()).count();

        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Object loaded = new Yaml(options).load(Files.readString(yamlFile, StandardCharsets.UTF_8));
        assertThat(loaded).as("ops-api.yaml 顶层必须是 mapping").isInstanceOf(Map.class);

        Map<?, ?> root = (Map<?, ?>) loaded;
        Object pathsValue = root.get("paths");
        assertThat(pathsValue).as("ops-api.yaml 必须且只能有一个 paths mapping")
                .isInstanceOf(Map.class);
        Map<?, ?> paths = (Map<?, ?>) pathsValue;

        assertThat(paths.size())
                .as("YAML 解析到的 path key 数必须与实际 path key 行数一致")
                .isEqualTo((int) textualPathKeys);

        Map<String, String> owners = new LinkedHashMap<>();
        Map<String, Set<String>> operations = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : paths.entrySet()) {
            String path = String.valueOf(entry.getKey());
            assertThat(isBusinessPath(path))
                    .as("API path 必须以白名单业务前缀开头: " + path)
                    .isTrue();
            assertThat(entry.getValue()).as("path item 必须是 mapping: " + path)
                    .isInstanceOf(Map.class);

            Map<?, ?> item = (Map<?, ?>) entry.getValue();
            Object ownerValue = item.get("x-mallops-service");
            assertThat(ownerValue).as("每条 path 必须有合法 x-mallops-service: " + path)
                    .isIn(SERVICES);
            String owner = String.valueOf(ownerValue);
            owners.put(path, owner);
            operations.put(path, new LinkedHashSet<>());

            for (Object methodValue : item.keySet()) {
                String method = String.valueOf(methodValue).toLowerCase();
                if (HTTP_METHODS.contains(method)) {
                    String operation = method.toUpperCase() + " " + path;
                    assertThat(operations.get(path).add(operation))
                            .as("同一 path 不允许重复 method: " + operation)
                            .isTrue();
                }
            }
            assertThat(operations.get(path)).as("path 至少有一个 HTTP method: " + path)
                    .isNotEmpty();
        }

        assertThat(owners).hasSize(paths.size());
        Map<String, Integer> ownerCounts = new LinkedHashMap<>();
        Map<String, Integer> operationCounts = new LinkedHashMap<>();
        for (String service : SERVICES) {
            ownerCounts.put(service, 0);
            operationCounts.put(service, 0);
        }
        for (Map.Entry<String, String> entry : owners.entrySet()) {
            ownerCounts.compute(entry.getValue(), (key, count) -> count + 1);
            operationCounts.compute(entry.getValue(),
                    (key, count) -> count + operations.get(entry.getKey()).size());
            if ("mall-ai".equals(entry.getValue())) {
                assertThat(isBusinessPath(entry.getKey()))
                        .as("mall-ai 路径必须在 A-P3 业务白名单内: " + entry.getKey())
                        .isTrue();
            }
        }

        int splitPathCount = ownerCounts.values().stream().mapToInt(Integer::intValue).sum();
        int splitOperationCount = operationCounts.values().stream().mapToInt(Integer::intValue).sum();
        assertThat(splitPathCount).isEqualTo(paths.size());
        assertThat(splitOperationCount)
                .isEqualTo(operations.values().stream().mapToInt(Set::size).sum());

        return new YamlContract(owners, operations, ownerCounts, operationCounts);
    }

    private static Set<String> normalizeOperations(Iterable<String> operations) {
        Set<String> normalized = new LinkedHashSet<>();
        for (String operation : operations) {
            int space = operation.indexOf(' ');
            String method = operation.substring(0, space);
            String path = operation.substring(space + 1);
            normalized.add(method + " " + PARAM_TOKEN.matcher(path).replaceAll("{}"));
        }
        return normalized;
    }

    private static String normalizeOperation(String operation) {
        int space = operation.indexOf(' ');
        String method = operation.substring(0, space);
        String path = operation.substring(space + 1);
        return method + " " + PARAM_TOKEN.matcher(path).replaceAll("{}");
    }

    private static Set<String> uniquePaths(Set<String> operations) {
        Set<String> paths = new LinkedHashSet<>();
        for (String operation : operations) {
            paths.add(operation.substring(operation.indexOf(' ') + 1));
        }
        return paths;
    }

    private static boolean isBusinessPath(String path) {
        return BUSINESS_PREFIXES.stream().anyMatch(path::startsWith);
    }

    private record YamlContract(
            Map<String, String> owners,
            Map<String, Set<String>> operations,
            Map<String, Integer> ownerCounts,
            Map<String, Integer> operationCounts) {

        int pathCount() {
            return paths().size();
        }

        int operationCount() {
            return operations.values().stream().mapToInt(Set::size).sum();
        }

        Set<String> operationsByService(String service) {
            Set<String> selected = new LinkedHashSet<>();
            for (Map.Entry<String, String> entry : owners.entrySet()) {
                if (service.equals(entry.getValue())) {
                    selected.addAll(operations.get(entry.getKey()));
                }
            }
            return selected;
        }

        private Set<String> paths() {
            return owners.keySet();
        }
    }
}
