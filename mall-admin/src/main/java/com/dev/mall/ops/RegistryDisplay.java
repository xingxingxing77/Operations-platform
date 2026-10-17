package com.dev.mall.ops;

import java.util.regex.Pattern;

/**
 * MO-D104-{@code WO-8}：注册表**可渲染字段**的 display-safe 净化（只在 API 响应面做，注册表真源不动）。
 *
 * <p>🔴 安全缺陷（WO-8 点名）：`impl_ref` 现读里印着内部凭据头名 {@code X-Mall-Internal-Token} 与
 * {@code /internal/...} 内部口路径，直接送到运维界面 = 把服务间凭据的形状与内网入口告诉浏览器。
 * 本类把这两类字符串与记号族从**展示串**里换掉；`file:line` 这类给开发者看的溯源信息保留。
 *
 * <p>⛔ 不在 {@code ActionRegistry} 里洗：那份是唯一真源，网关/校验读的也是它；洗的是**响应视图**。
 * 前端已有一份同样的记号净化（{@code opsRegistryText}）；这里补的是前端洗不到的**凭据/路径**两族。
 */
public final class RegistryDisplay {

    static final String TOKEN_PLACEHOLDER = "服务间凭据（仅服务端）";
    static final String INTERNAL_PLACEHOLDER = "服务间内部口（仅服务端）";

    /** 头名 / env 名 / 配置键三种写法。 */
    private static final Pattern TOKEN_NAMES = Pattern.compile(
            "X-Mall-Internal-Token|MALL_INTERNAL_TOKEN|mall\\.internal\\.token");
    /** {@code /internal/} 起头的路径（到空白/中文/分号/逗号/右括号为止）。 */
    private static final Pattern INTERNAL_PATHS = Pattern.compile(
            "/internal/[A-Za-z0-9_./{}\\-]*");
    /** 记号族（与前端 {@code opsRegistryText} 同一集合）。 */
    private static final Pattern MARKERS = Pattern.compile("[⛔🔴🟠🆕⚠✅🚧❌❗⏳]");

    private RegistryDisplay() {
    }

    public static String safe(String text) {
        if (text == null) {
            return null;
        }
        String s = TOKEN_NAMES.matcher(text).replaceAll(TOKEN_PLACEHOLDER);
        s = INTERNAL_PATHS.matcher(s).replaceAll(INTERNAL_PLACEHOLDER);
        s = MARKERS.matcher(s).replaceAll("");
        s = s.replace("**", "");
        return s.replaceAll("[ \\t]{2,}", " ").trim();
    }
}
