package com.dev.mall.ops;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MallOps 动作注册表：装载 `document/ops/actions.yaml`（唯一真源）并逐条启动校验。
 *
 * <p>fail-loud（拒绝启动）的判据：缺格 / 重名 / `impl_ref` 空 / `risk_level` 越界 / `idempotency_scope`
 * 形状非法 / `params_schema` 契约残缺 / `l3_forbidden` 带 `enabled=true` —— 任一即抛
 * `IllegalStateException`；⛔ 无"读内置清单"的降级路径，⛔ 运行时注册/改动作（8.47/8.50 (a)）。
 *
 * <p>整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}（与 A 组读口同门控；缺省不注册）。
 * 文件位置可用 `mall.ops.actions.location` 覆盖；缺省探测 `../document/ops/actions.yaml` 与
 * `document/ops/actions.yaml` 两个候选（cwd = 模块目录 / 仓库根，同 AdminItMiddleware 的纪律）。
 */
@Component
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class ActionRegistry {

    private static final Logger LOGGER = LoggerFactory.getLogger(ActionRegistry.class);

    private static final Set<String> PARAM_TYPES = Set.of("int", "long", "string", "decimal", "bool", "enum");

    private final List<Map<String, Object>> items;
    private final Map<String, Map<String, Object>> schemas;
    /** MO-D104-WO-7：注册表内容指纹（SHA-256 of 原文，去 CR 归一）—— `registry_version` 不随内容涨，指纹才是漂移凭据。 */
    private final String fingerprint;

    @Autowired
    public ActionRegistry(@Value("${mall.ops.actions.location:}") String location) {
        this(resolveLocation(location));
    }

    /** 供判据与工具按显式路径装载（同一套解析与校验；失败同样抛 {@link IllegalStateException}）。 */
    public static ActionRegistry fromFile(Path path) {
        return new ActionRegistry(path);
    }

    private ActionRegistry(Path path) {
        Object loaded;
        String text;
        try {
            // WO-7：指纹口径 = 原文去 CR 后取 SHA-256（跨平台换行归一；任何一行内容变化 ⇒ 指纹必变）
            text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8).replace("\r", "");
            this.fingerprint = sha256Hex(text);
            loaded = new Yaml().load(text);
        } catch (IOException e) {
            throw new IllegalStateException("动作注册表读取失败：" + path.toAbsolutePath() + "：" + e.getMessage(), e);
        } catch (RuntimeException e) {
            throw new IllegalStateException("动作注册表 YAML 解析失败：" + path.toAbsolutePath() + "：" + e.getMessage(), e);
        }
        if (!(loaded instanceof Map)) {
            throw new IllegalStateException("动作注册表格式非法：" + path.toAbsolutePath() + "：根节点必须是映射");
        }
        Map<String, Object> root = castMap(loaded);
        Object actionsRaw = root.get("actions");
        if (!(actionsRaw instanceof List) || ((List<?>) actionsRaw).isEmpty()) {
            throw new IllegalStateException("动作注册表格式非法：" + path.toAbsolutePath() + "：actions 必须是非空列表");
        }

        List<String> errors = new ArrayList<>();
        if (!(root.get("registry_version") instanceof Integer)) {
            errors.add("缺 registry_version（整数）");
        }
        Map<String, Object> domains = asMap(root.get("domains"));
        if (domains == null || domains.isEmpty()) {
            errors.add("缺 domains（域枚举映射）");
        }
        Map<String, Object> statusEnum = asMap(root.get("status_enum"));
        if (statusEnum == null || statusEnum.isEmpty()) {
            errors.add("缺 status_enum（档位枚举映射）");
        }

        List<Map<String, Object>> builtItems = new ArrayList<>();
        Map<String, Map<String, Object>> builtSchemas = new LinkedHashMap<>();
        int index = 0;
        for (Object itemRaw : (List<?>) actionsRaw) {
            index++;
            Map<String, Object> action = asMap(itemRaw);
            if (action == null) {
                errors.add("第 " + index + " 条动作不是映射");
                continue;
            }
            validateAction(errors, index, action, domains, statusEnum, builtSchemas);
            String name = text(action.get("action_id"));
            if (name == null || name.isBlank() || builtSchemas.containsKey(name)) {
                continue; // 坏条目/重名条目不带进视图（错误已记，随后整体 fail-loud）
            }
            builtItems.add(itemView(name, action));
            builtSchemas.put(name, schemaView(name, action));
        }
        if (!errors.isEmpty()) {
            throw new IllegalStateException("动作注册表校验失败（" + path.toAbsolutePath() + "）："
                    + String.join("；", errors));
        }

        this.items = List.copyOf(builtItems);
        this.schemas = Map.copyOf(builtSchemas);
        LOGGER.info("动作注册表装载完成：{} 条动作（registry_version={}，来源={}）",
                builtItems.size(), root.get("registry_version"), path.toAbsolutePath());
    }

    /** 注册表全量视图（04 §A6 ActionItem[]：含未启用动作与档位、原因）。 */
    public List<Map<String, Object>> list() {
        return items;
    }

    /** 注册表内容指纹（64 位小写 hex；同一份文件恒等、改一行必变 —— WO-7 的漂移凭据）。 */
    public String fingerprint() {
        return fingerprint;
    }

    private static String sha256Hex(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用：" + e.getMessage(), e);
        }
    }

    /** 某动作的参数契约视图（04 §A6 ActionSchema）；未注册 ⇒ null。 */
    public Map<String, Object> schema(String name) {
        return schemas.get(name);
    }

    /**
     * 该动作**是否需要人工审批**（`approval_required` 格，8.47；L1/L0 = false，L2/L3 = true）。
     *
     * <p>🔴 失败关闭：未注册 / 字段缺失一律返回 {@code true}（= 按需审批那一路，⛔ 不放行免审批执行）。
     * 网关据此决定执行入口走「APPROVED(4)→EXECUTING(5)」还是「PRECHECKED(2)→EXECUTING(5)」（后者
     * 是 `Plan1/03 §4.1` 为 L1 新增的免审批边，只在 `risk_level=1` 时数据库侧放行）。
     */
    public boolean approvalRequired(String name) {
        for (Map<String, Object> item : items) {
            if (name != null && name.equals(item.get("name"))) {
                return !Boolean.FALSE.equals(item.get("approval_required"));
            }
        }
        return true;
    }

    /** 该动作是否已启用（`enabled` 格）；未注册 / 缺失一律 {@code false}（失败关闭）。 */
    public boolean enabled(String name) {
        for (Map<String, Object> item : items) {
            if (name != null && name.equals(item.get("name"))) {
                return Boolean.TRUE.equals(item.get("enabled"));
            }
        }
        return false;
    }

    private static void validateAction(List<String> errors, int index, Map<String, Object> a,
                                       Map<String, Object> domains, Map<String, Object> statusEnum,
                                       Map<String, Map<String, Object>> seen) {
        String name = text(a.get("action_id"));
        String who = (name == null || name.isBlank()) ? "第 " + index + " 条动作" : "动作 " + name;
        if (name == null || name.isBlank()) {
            errors.add(who + "缺格 action_id");
        } else if (seen.containsKey(name)) {
            errors.add("重名 action_id=" + name);
        }

        requireNonBlank(errors, who, a, "domain");
        String domain = text(a.get("domain"));
        if (domains != null && domain != null && !domain.isBlank() && !domains.containsKey(domain)) {
            errors.add(who + " domain 不在 domains 枚举：" + domain);
        }
        requireNonBlank(errors, who, a, "target_object");
        validateParamsSchema(errors, who, a);
        validateRiskLevel(errors, who, a);
        validateIdempotencyScope(errors, who, a);
        if (!(a.get("preconditions") instanceof List)) {
            errors.add(who + "缺格 preconditions（清单，可为空）");
        }
        requireNonBlank(errors, who, a, "lock_rule");
        requireBoolean(errors, who, a, "approval_required");
        requireNonBlank(errors, who, a, "recovery_policy");
        requireNonBlank(errors, who, a, "verifier");
        requireNonBlank(errors, who, a, "impl_ref");
        requireBoolean(errors, who, a, "enabled");
        requireNonBlank(errors, who, a, "status");
        String status = text(a.get("status"));
        if (statusEnum != null && status != null && !status.isBlank() && !statusEnum.containsKey(status)) {
            errors.add(who + " status 不在 status_enum：" + status);
        }
        requireNonBlank(errors, who, a, "status_reason");
        if ("l3_forbidden".equals(status) && Boolean.TRUE.equals(a.get("enabled"))) {
            errors.add(who + " l3_forbidden 不许 enabled=true（⛔ L3 永不自主）");
        }
    }

    private static void validateParamsSchema(List<String> errors, String who, Map<String, Object> a) {
        Map<String, Object> params = asMap(a.get("params_schema"));
        if (params == null) {
            errors.add(who + "缺格 params_schema");
            return;
        }
        Object schemaVersion = params.get("schema_version");
        if (!(schemaVersion instanceof Integer) || (Integer) schemaVersion < 1) {
            errors.add(who + " params_schema.schema_version 必须是 ≥1 的整数");
        }
        Object fields = params.get("fields");
        if (!(fields instanceof List) || ((List<?>) fields).isEmpty()) {
            errors.add(who + " params_schema.fields 必须是非空列表");
            return;
        }
        for (Object fieldRaw : (List<?>) fields) {
            Map<String, Object> field = asMap(fieldRaw);
            if (field == null) {
                errors.add(who + " params_schema.fields 里有一项不是映射");
                continue;
            }
            String fieldName = text(field.get("name"));
            if (fieldName == null || fieldName.isBlank()) {
                errors.add(who + " params_schema 参数字段缺 name");
            }
            Object type = field.get("type");
            if (!(type instanceof String) || !PARAM_TYPES.contains(type)) {
                errors.add(who + " params_schema 参数字段 " + fieldName + " 的 type 不在 " + PARAM_TYPES);
            }
            if (!(field.get("required") instanceof Boolean)) {
                errors.add(who + " params_schema 参数字段 " + fieldName + " 缺 required（布尔）");
            }
        }
    }

    private static void validateRiskLevel(List<String> errors, String who, Map<String, Object> a) {
        Object risk = a.get("risk_level");
        if (!(risk instanceof Integer) || (Integer) risk < 0 || (Integer) risk > 3) {
            errors.add(who + " risk_level 必须是 0..3 的整数（L0~L3）");
        }
    }

    private static void validateIdempotencyScope(List<String> errors, String who, Map<String, Object> a) {
        String scope = text(a.get("idempotency_scope"));
        if (scope == null || scope.isBlank()) {
            errors.add(who + "缺格 idempotency_scope");
            return;
        }
        if ("readonly".equals(scope)) {
            return;
        }
        String[] segments = scope.split(":", -1);
        boolean legal = segments.length >= 3;
        for (String segment : segments) {
            if (segment.isBlank()) {
                legal = false;
            }
        }
        if (!legal) {
            errors.add(who + " idempotency_scope 形状非法（只读用 readonly；可执行须三段以上非空）：" + scope);
        }
    }

    private static void requireNonBlank(List<String> errors, String who, Map<String, Object> a, String key) {
        String value = text(a.get(key));
        if (value == null || value.isBlank()) {
            errors.add(who + "缺格 " + key);
        }
    }

    private static void requireBoolean(List<String> errors, String who, Map<String, Object> a, String key) {
        if (!(a.get(key) instanceof Boolean)) {
            errors.add(who + "缺格 " + key + "（布尔）");
        }
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> itemView(String name, Map<String, Object> a) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        item.put("domain", a.get("domain"));
        item.put("target_object", a.get("target_object"));
        item.put("risk_level", a.get("risk_level"));
        item.put("enabled", a.get("enabled"));
        item.put("status", a.get("status"));
        item.put("status_reason", a.get("status_reason"));
        item.put("approval_required", a.get("approval_required"));
        item.put("idempotency_scope", a.get("idempotency_scope"));
        item.put("verifier", a.get("verifier"));
        item.put("impl_ref", a.get("impl_ref"));
        // WO-9：可机器判定的禁用原因码（如 REFUND_CHANNEL_UNVERIFIED；无 ⇒ null）
        item.put("disabled_reason_code", a.get("disabled_reason_code"));
        return item;
    }

    private static Map<String, Object> schemaView(String name, Map<String, Object> a) {
        Map<String, Object> params = asMap(a.get("params_schema"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("name", name);
        schema.put("schema_version", params == null ? null : params.get("schema_version"));
        schema.put("fields", params == null ? null : params.get("fields"));
        schema.put("preconditions", a.get("preconditions"));
        schema.put("recovery_policy", a.get("recovery_policy"));
        schema.put("lock_rule", a.get("lock_rule"));
        return schema;
    }

    private static Path resolveLocation(String configured) {
        if (configured != null && !configured.isBlank()) {
            Path path = Path.of(configured);
            if (!Files.isRegularFile(path)) {
                throw new IllegalStateException("动作注册表文件不存在：" + path.toAbsolutePath()
                        + "（来自 mall.ops.actions.location）");
            }
            return path;
        }
        List<Path> candidates = List.of(
                Path.of("..", "document", "ops", "actions.yaml"),
                Path.of("document", "ops", "actions.yaml"));
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到动作注册表 document/ops/actions.yaml（工作目录="
                + Path.of("").toAbsolutePath() + "，试过 " + candidates
                + "；可用 mall.ops.actions.location 指定）");
    }
}
