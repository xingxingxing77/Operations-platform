package com.dev.mall.ops;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MO-D104-{@code WO-7}：注册表内容指纹（无容器）。
 *
 * <p>三格：① 同一份文件两次装载指纹恒等（64 hex）；② **CRLF 副本指纹不变**（跨平台换行归一）；
 * ③ **改一行内容指纹必须变**（`registry_version` 不随内容涨，漂移凭据只能是指纹）。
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
