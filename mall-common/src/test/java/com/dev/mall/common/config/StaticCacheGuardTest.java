package com.dev.mall.common.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 静态检查（R-P4-9 第 (l)(m) 步）：不启动任何程序，只扫全仓主代码。
 *
 * <p>① 不许出现无约束的类名反序列化标记（{@code LaissezFaireSubTypeValidator} / {@code enableDefaultTyping(}）；
 * ② 不许出现 Spring Cache 注解与 {@code RedisCacheManager}（死配置已删，不许再回来）。
 * 两条各配阳性对照：喂一行含该标记的字符串必须能报出来，否则扫描本身是摆设。
 */
class StaticCacheGuardTest {

    private static final List<String> CLASS_TYPING_MARKERS =
            List.of("LaissezFaireSubTypeValidator", "enableDefaultTyping(");
    private static final List<String> CACHE_MARKERS =
            List.of("@Cacheable", "@CachePut", "@CacheEvict", "@EnableCaching", "RedisCacheManager");

    static List<String> violations(String text, List<String> markers) {
        return Arrays.stream(text.split("\\r?\\n"))
                .filter(line -> markers.stream().anyMatch(line::contains))
                .collect(Collectors.toList());
    }

    private static Path repoRoot() {
        Path p = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (p != null) {
            if (Files.isDirectory(p.resolve("mall-common")) && Files.isDirectory(p.resolve("mall-admin"))) {
                return p;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("找不到仓库根目录（应从模块目录或其子目录运行）");
    }

    private static List<Path> mainCodeFiles(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            return paths.filter(Files::isRegularFile)
                    .filter(p -> p.toString().replace('\\', '/').matches(".*/mall-[^/]+/src/main/.*"))
                    .filter(p -> p.toString().endsWith(".java") || p.toString().endsWith(".xml")
                            || p.toString().endsWith(".yml") || p.toString().endsWith(".yaml"))
                    .collect(Collectors.toList());
        }
    }

    private static List<String> scanMainCode(List<String> markers) throws IOException {
        Path root = repoRoot();
        List<String> hits = new ArrayList<>();
        for (Path p : mainCodeFiles(root)) {
            try {
                List<String> v = violations(Files.readString(p), markers);
                if (!v.isEmpty()) {
                    hits.add(root.relativize(p) + " => " + v.get(0).trim());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
        return hits;
    }

    @Test
    @DisplayName("静态检查前提（阳性对照）：扫描过滤器确实命中了已知主代码文件，避免空结果恒绿")
    void scanActuallySeesKnownMainFile() throws IOException {
        Path root = repoRoot();
        List<String> relative = mainCodeFiles(root).stream()
                .map(p -> root.relativize(p).toString().replace('\\', '/'))
                .collect(Collectors.toList());
        assertThat(relative).as("扫描过滤器改坏时两条全仓检查会在空结果上假绿")
                .isNotEmpty()
                .contains("mall-common/src/main/java/com/dev/mall/common/config/BaseRedisConfig.java");
    }

    @Test
    @DisplayName("静态检查①：全仓主代码没有无约束的类名还原标记")
    void mainCodeHasNoUnboundedClassTyping() throws IOException {
        assertThat(scanMainCode(CLASS_TYPING_MARKERS))
                .as("主代码出现了 LaissezFaire / enableDefaultTyping（会把类名当类型还原依据）")
                .isEmpty();
    }

    @Test
    @DisplayName("静态检查①阳性对照：喂一行 activateDefaultTyping(LaissezFaireSubTypeValidator 必须报出来")
    void positiveControlDetectsUnboundedTyping() {
        assertThat(violations("objectMapper.activateDefaultTyping(LaissezFaireSubTypeValidator.instance, ...);",
                CLASS_TYPING_MARKERS)).isNotEmpty();
    }

    @Test
    @DisplayName("静态检查②：全仓主代码没有 @Cacheable/@CachePut/@CacheEvict/@EnableCaching/RedisCacheManager")
    void mainCodeHasNoDeadSpringCacheConfig() throws IOException {
        assertThat(scanMainCode(CACHE_MARKERS))
                .as("主代码出现了 Spring Cache 注解或 RedisCacheManager（死配置已被删，不许再回来）")
                .isEmpty();
    }

    @Test
    @DisplayName("静态检查②阳性对照：喂一行 @Cacheable / RedisCacheManager 必须报出来")
    void positiveControlDetectsCacheMarkers() {
        assertThat(violations("@Cacheable(\"x\")", CACHE_MARKERS)).isNotEmpty();
        assertThat(violations("public RedisCacheManager redisCacheManager()", CACHE_MARKERS)).isNotEmpty();
    }
}
