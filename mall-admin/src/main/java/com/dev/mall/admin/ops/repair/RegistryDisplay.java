package com.dev.mall.admin.ops.repair;

import java.util.regex.Pattern;

/**
 * 注册表展示文本的净化：只在 API 响应面替换敏感内容，注册表数据源（{@code ActionRegistry}）不动。
 *
 * <p>注册表字段（如 {@code impl_ref}）里会出现内部凭据头名 {@code X-Mall-Internal-Token}、
 * 配置键 {@code MALL_INTERNAL_TOKEN} 与 {@code /internal/...} 内部接口路径，直接渲染到运维界面
 * 等于把服务间凭据的形状与内网入口暴露给浏览器。本类把这两类字符串从<b>展示串</b>里替换成占位文案；
 * {@code file:line} 这类给开发者看的溯源信息保留。
 *
 * <p>刻意不在 {@code ActionRegistry} 里清洗：那是唯一数据源，网关与校验读的也是原文，这里洗的只是响应视图。
 * 前端已有一份同样的标记符号净化（{@code opsRegistryText}）；这里补的是前端洗不到的凭据与路径两类。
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

    /** 返回净化后的展示文本；入参为 null 时原样返回 null。 */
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
