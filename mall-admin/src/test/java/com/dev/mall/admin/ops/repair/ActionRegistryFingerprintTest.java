package com.dev.mall.admin.ops.repair;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 动作注册表（{@code document/ops/actions.yaml}）的内容指纹，不起容器，只读文件。
 *
 * <p>验证三件事：同一份文件两次装载，指纹恒等且是 64 位十六进制；换成 CRLF 换行的副本，指纹不变
 * （换行风格不算内容变化）；改一行内容，指纹必须变 —— {@code registry_version} 不会随内容自动增长，
 * 能发现内容漂移的只有这个指纹。
 */
class ActionRegistryFingerprintTest {

    private static Path registry() {
        Path here = Paths.get("").toAbsolutePath().normalize();
        for (Path candidate : List.of(here.resolve("../document/ops/actions.yaml").normalize(),
                here.resolve("document/ops/actions.yaml"))) {
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到 document/ops/actions.yaml（cwd=" + here + "）");
    }

    @Test
    void fingerprintIsStableAcrossLoadsAndLineEndings() throws Exception {
        Path src = registry();
        String fp1 = ActionRegistry.fromFile(src).fingerprint();
        String fp2 = ActionRegistry.fromFile(src).fingerprint();

        assertThat(fp1).matches("[0-9a-f]{64}");
        assertThat(fp2).as("同一份文件两次装载必须恒等").isEqualTo(fp1);

        String text = Files.readString(src, StandardCharsets.UTF_8);
        Path crlf = Files.createTempFile("actions-crlf", ".yaml");
        try {
            Files.writeString(crlf, text.replace("\n", "\r\n"), StandardCharsets.UTF_8);
            assertThat(ActionRegistry.fromFile(crlf).fingerprint())
                    .as("换行风格不是内容变化（去 CR 归一）").isEqualTo(fp1);
        } finally {
            Files.deleteIfExists(crlf);
        }
    }

    @Test
    void oneLineChangeChangesTheFingerprint() throws Exception {
        Path src = registry();
        String fp1 = ActionRegistry.fromFile(src).fingerprint();
        String text = Files.readString(src, StandardCharsets.UTF_8);
        String changed = text.replaceFirst("(?m)^updated_at: \".*\"$", "updated_at: \"2026-10-17\"");
        assertThat(changed).as("判据要真改到一行").isNotEqualTo(text);

        Path mod = Files.createTempFile("actions-mod", ".yaml");
        try {
            Files.writeString(mod, changed, StandardCharsets.UTF_8);
            assertThat(ActionRegistry.fromFile(mod).fingerprint())
                    .as("改一行内容 ⇒ 指纹必须变").isNotEqualTo(fp1);
        } finally {
            Files.deleteIfExists(mod);
        }
    }
}
