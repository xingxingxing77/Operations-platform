package com.dev.mall.it;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** MO-M12wf-9 一次性工装：重生成 ops-api.paths.generated.txt（控制器映射变了）。 */
public final class RegenerateSnapshot {
    public static void main(String[] args) throws Exception {
        Path root = OpsApiProjectionGenerator.findRoot();
        Path snapshot = OpsApiProjectionGenerator.generatedFile(root);
        String fresh = OpsApiProjectionGenerator.generate(root);
        Files.writeString(snapshot, fresh, StandardCharsets.UTF_8);
        System.out.println("regenerated: " + snapshot + " (" + fresh.length() + " B)");
    }
}
