package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.repair.ActionRegistry;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.ops.repair.OpsActionController;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运维动作目录两个接口响应的展示安全（display-safe，无容器）。
 *
 * <p>背景：注册表源文件 {@code actions.yaml} 里包含 {@code /internal/...} 内部接口路径、服务间凭据头名
 * 与一批提示 emoji——这些是运维排障要读的实现线索，必须保留；但直接送到浏览器就是信息泄漏。
 * 净化只在 {@code OpsActionController} 的响应视图上做（{@code RegistryDisplay.safe}），不允许清洗源文件本身。
 *
 * <p>三个用例：目录口响应体与指纹；每个动作的 Schema 口响应体；以及反向对照——源文件里上述串仍然存在，
 * 证明净化只发生在展示投影层（若有人去清洗源文件，最后一个用例会失败）。
 */
class ActionRegistryDisplaySafeTest {

    /** 展示层要剥掉的 emoji 标记集合（与 {@code RegistryDisplay.MARKERS} / 前端 {@code opsRegistryText} 同一集合）。 */
    private static final String MARKERS = "[⛔🔴🟠🆕⚠✅🚧❌❗⏳]";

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

    private static OpsActionController controller(ActionRegistry registry) {
        OpsActionController controller = new OpsActionController();
        ReflectionTestUtils.setField(controller, "actionRegistry", registry);
        return controller;
    }

    /** 把响应体里所有字符串值拼成一段，便于整体断言（仅供测试使用，不用于生产）。 */
    private static String flatten(Object value) {
        StringBuilder sb = new StringBuilder();
        collect(value, sb);
        return sb.toString();
    }

    private static void collect(Object value, StringBuilder sb) {
        if (value == null) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            map.forEach((k, v) -> {
                sb.append(k).append('=');
                collect(v, sb);
                sb.append(';');
            });
        } else if (value instanceof Iterable<?> it) {
            for (Object item : it) {
                collect(item, sb);
            }
        } else {
            sb.append(value);
        }
    }

    private static void assertNoInternalSecrets(String body, String where) {
        assertThat(body)
                .as("%s：⛔ 不得出现 /internal/ 内部口路径（浏览器不该知道内网入口）", where)
                .doesNotContain("/internal/");
        assertThat(body)
                .as("%s：⛔ 不得出现服务间凭据头名/env 名", where)
                .doesNotContain("X-Mall-Internal-Token")
                .doesNotContain("MALL_INTERNAL_TOKEN")
                .doesNotContain("mall.internal.token");
        assertThat(body)
                .as("%s：⛔ 不得出现记号族 emoji（前端另有一份同名净化，日志串要干净）", where)
                .doesNotMatch("(?s).*" + MARKERS + ".*");
        assertThat(body)
                .as("%s：展示串里的 ** 强调符要剥掉", where)
                .doesNotContain("**");
    }

    @Test
    void listResponseIsDisplaySafeAndCarriesFingerprint() throws Exception {
        ActionRegistry registry = ActionRegistry.fromFile(registry());
        ResponseEntity<CommonResult<List<Map<String, Object>>>> resp = controller(registry).list();

        List<Map<String, Object>> rows = resp.getBody() == null ? List.of() : resp.getBody().getData();
        assertThat(rows).as("目录口要有动作行").isNotEmpty();

        String body = flatten(rows);
        assertNoInternalSecrets(body, "GET /ops/actions");

        // 指纹随行下发 + 同名响应头（前端据此确认拿到的目录与本次注册表一致）
        String fp = registry.fingerprint();
        assertThat(resp.getHeaders().getFirst("X-Ops-Registry-Fingerprint"))
                .as("响应头要带注册表指纹").isEqualTo(fp);
        for (Map<String, Object> row : rows) {
            assertThat(row.get("registry_fingerprint")).as("每行都要带同一枚指纹").isEqualTo(fp);
        }
    }

    @Test
    void schemaResponseIsDisplaySafe() throws Exception {
        ActionRegistry registry = ActionRegistry.fromFile(registry());
        OpsActionController api = controller(registry);

        int checked = 0;
        for (Map<String, Object> item : registry.list()) {
            Object name = item.get("name");
            if (!(name instanceof String action)) {
                continue;
            }
            CommonResult<Map<String, Object>> result = api.schema(action);
            assertThat(result).as("已注册动作必须有 schema：" + action).isNotNull();
            String body = flatten(result.getData());
            assertNoInternalSecrets(body, "GET /ops/actions/" + action + "/schema");
            checked++;
        }
        assertThat(checked).as("逐个动作都过一遍（含 lock_rule 带内部口的几枚）").isGreaterThanOrEqualTo(20);
    }

    @Test
    void registrySourceStillKeepsOperationalDetail() throws Exception {
        String source = Files.readString(registry(), StandardCharsets.UTF_8);

        assertThat(source)
                .as("阳性对照：真源里 /internal/ 与记号族**必须还在**（净化只许发生在投影层）")
                .contains("/internal/")
                .contains("⛔");
        assertThat(source)
                .as("阳性对照：真源里 lock_rule 的实现细节是运维要看的，⛔ 不许被洗")
                .contains("lock_rule");
    }
}
