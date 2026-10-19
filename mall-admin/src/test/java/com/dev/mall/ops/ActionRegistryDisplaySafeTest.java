package com.dev.mall.ops;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.controller.OpsActionController;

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
 * MO-D104-{@code WO-8}：动作目录两口的 **display-safe** 判据（无容器）。
 *
 * <p>为什么要有这一格：注册表真源 {@code actions.yaml} 里印着 {@code /internal/...} 内部口路径与
 * 服务间凭据头名、还有一堆记号族 emoji —— 那是**运维要读的实现线索**（⛔ 不能删），但送到浏览器
 * 就是泄漏。净化只在 {@code OpsActionController} 的响应视图上做（{@code RegistryDisplay.safe}），
 * ⛔ 不许去洗真源。
 *
 * <p>三格：① 目录口响应体与指纹；② Schema 口响应体；③ **阳性对照** —— 真源里那两类串仍在
 * （证明净化只发生在投影层，谁把真源洗了这一格立刻红）。
 */
class ActionRegistryDisplaySafeTest {

    /** 记号族（与 {@code RegistryDisplay.MARKERS} / 前端 {@code opsRegistryText} 同一集合）。 */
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

    /** 把响应体里所有字符串值拼成一段，便于整体断言（⛔ 只用于判据，不用于生产）。 */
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

        // WO-7：指纹随行下发 + 同名响应头（前端「夹具没漂」的唯一凭据）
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
