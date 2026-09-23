package com.dev.mall.common.log;

import cn.hutool.json.JSONUtil;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * WebLog 的入参/出参脱敏与截断（T-38）。
 * 纯函数，不依赖容器与中间件，随 mvn test 默认可跑。
 */
public final class WebLogSanitizer {
    public static final String MASKED = "******";
    /**
     * 精确键名（大小写不敏感）。默认覆盖本仓所有会带凭据的字段名，
     * 新增登录/回调类接口时如果字段名不在这里，就必须补这里
     */
    public static final Set<String> DEFAULT_EXACT_KEYS = Set.of(
            "password", "pwd", "authcode", "token", "tokenhead", "accesstoken", "authorization",
            "secret", "secretkey", "accesskey", "accesskeyid", "signature", "sign", "privatekey",
            "credential", "verifier");
    /**
     * 子串匹配（大小写不敏感）：防 userPassword / refreshToken 这类派生命名漏网。
     * 代价是 deviceToken 之类也会被遮，日志场景下宁可多遮不可漏遮
     */
    public static final List<String> SUBSTR_KEYS = List.of(
            "password", "passwd", "secret", "token", "authcode", "signature", "privatekey", "credential");

    private WebLogSanitizer() {
    }

    /**
     * 先把任意对象转成「可遍历的 JSON 形态」，避免在遍历反射字段时踩到循环引用。
     * 标量原样返回；hutool 解析不动的对象退化成字符串。
     */
    public static Object toJsonLike(Object value) {
        if (value == null || value instanceof CharSequence || value instanceof Number
                || value instanceof Boolean || value instanceof Character || value instanceof Enum<?>) {
            return value;
        }
        try {
            return JSONUtil.parse(value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    /**
     * 返回一棵**新**的树，绝不改动入参（响应体对象本身还要继续返回给调用方，
     * 就地改写会把 token 从响应里抹掉，变成业务故障）
     */
    @SuppressWarnings("unchecked")
    public static Object mask(Object value, Set<String> exactKeys, int maxValueChars) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                copy.put(key, isSensitive(key, exactKeys) ? MASKED : mask(entry.getValue(), exactKeys, maxValueChars));
            }
            return copy;
        }
        if (value instanceof Collection<?> collection) {
            List<Object> copy = new ArrayList<>(collection.size());
            for (Object item : collection) {
                copy.add(mask(item, exactKeys, maxValueChars));
            }
            return copy;
        }
        if (value instanceof Object[] array) {
            List<Object> copy = new ArrayList<>(array.length);
            for (Object item : array) {
                copy.add(mask(item, exactKeys, maxValueChars));
            }
            return copy;
        }
        if (value instanceof String text) {
            return truncate(text, maxValueChars);
        }
        return value;
    }

    static boolean isSensitive(String key, Set<String> exactKeys) {
        String lower = key.toLowerCase(Locale.ROOT);
        if (exactKeys.contains(lower)) {
            return true;
        }
        for (String needle : SUBSTR_KEYS) {
            if (lower.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    static String truncate(String text, int maxValueChars) {
        if (maxValueChars <= 0 || text.length() <= maxValueChars) {
            return text;
        }
        return text.substring(0, maxValueChars) + "...(truncated," + text.length() + ")";
    }

    // ───────────────── 拍板 #10：字段级 @SensitiveField ─────────────────

    /** 对象图最多看这么多层，防深层嵌套把日志路径拖慢 */
    private static final int MAX_ANNOTATED_DEPTH = 6;
    /** 对象图最多访问这么多节点，防大对象树（分页结果、Example 之类）无界展开 */
    private static final int MAX_ANNOTATED_NODES = 500;

    /**
     * 从对象图里收集 {@link SensitiveField} 标注的字段名（小写）。
     *
     * <p>🔴 为什么按**运行时对象**递归、而不是扫类结构：响应普遍是 {@code CommonResult<T>} 包一层，
     * {@code T} 在运行期已被擦除（{@code getClass()} 只看得到 {@code CommonResult}），
     * 扫类结构根本走不到里面那个 DTO。
     *
     * <p>只读字段、不调 getter（不触发懒加载与业务逻辑）；Map/集合/数组按元素展开；
     * JDK 类型（{@code java.*}/{@code jakarta.*}/标量）不再往下走。带深度与节点数双上限。
     *
     * <p>⚠️ 整段包在 try/catch 里：这是**记日志**路径，反射遇到缺类的字段
     * （{@code getDeclaredFields()} 可能抛 {@code NoClassDefFoundError}）绝不能把业务请求带崩；
     * 出问题时退化成「只拿到已经收集到的那些键」，其余仍由名字表兜底。
     */
    public static Set<String> annotatedSensitiveKeys(Object value) {
        Set<String> keys = new HashSet<>();
        if (value == null) {
            return keys;
        }
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Object> queue = new ArrayDeque<>();
        Deque<Integer> depths = new ArrayDeque<>();
        queue.add(value);
        depths.add(0);
        int visited = 0;
        try {
            while (!queue.isEmpty() && visited++ < MAX_ANNOTATED_NODES) {
                Object node = queue.poll();
                int depth = depths.poll();
                if (node == null || seen.contains(node)) {
                    continue;
                }
                seen.add(node);
                // 🔴 数组要**先于** skip() 处理：切面传进来的实参本身就是一个 Object[]，
                //    若先走 skip()（它对数组返回 true）则整棵参数树根本不会被扫描
                if (node.getClass().isArray()) {
                    if (depth < MAX_ANNOTATED_DEPTH) {
                        int n = java.lang.reflect.Array.getLength(node);
                        for (int i = 0; i < n; i++) {
                            queue.add(java.lang.reflect.Array.get(node, i));
                            depths.add(depth + 1);
                        }
                    }
                    continue;
                }
                if (skip(node.getClass())) {
                    continue;
                }
                if (node instanceof Map<?, ?> map) {
                    if (depth < MAX_ANNOTATED_DEPTH) {
                        for (Object v : map.values()) {
                            queue.add(v);
                            depths.add(depth + 1);
                        }
                    }
                    continue;
                }
                if (node instanceof Collection<?> collection) {
                    if (depth < MAX_ANNOTATED_DEPTH) {
                        for (Object v : collection) {
                            queue.add(v);
                            depths.add(depth + 1);
                        }
                    }
                    continue;
                }
                if (depth >= MAX_ANNOTATED_DEPTH) {
                    continue;
                }
                for (Class<?> c = node.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field field : c.getDeclaredFields()) {
                        if (field.isSynthetic() || Modifier.isStatic(field.getModifiers())) {
                            continue;
                        }
                        if (field.isAnnotationPresent(SensitiveField.class)) {
                            keys.add(field.getName().toLowerCase(Locale.ROOT));
                            continue;
                        }
                        field.setAccessible(true);
                        queue.add(field.get(node));
                        depths.add(depth + 1);
                    }
                }
            }
        } catch (Throwable ignore) {
            // 见方法注释：日志路径宁可不遮全，也不能把请求带崩
        }
        return keys;
    }

    /** 标量/JDK 类型不再往下走（枚举、时间、Class 之类没有我们的注解）；数组由调用方单独处理 */
    private static boolean skip(Class<?> type) {
        if (type.isPrimitive() || type.isEnum()
                || CharSequence.class.isAssignableFrom(type) || Number.class.isAssignableFrom(type)
                || Boolean.class == type || Character.class == type || Class.class == type) {
            return true;
        }
        Package pkg = type.getPackage();
        if (pkg == null) {
            return false;
        }
        String name = pkg.getName();
        return name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jakarta.")
                || name.startsWith("sun.") || name.startsWith("com.sun.");
    }
}
