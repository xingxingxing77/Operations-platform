package com.dev.mall.common.log;

import cn.hutool.json.JSONUtil;

import java.util.ArrayList;
import java.util.Collection;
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
}
