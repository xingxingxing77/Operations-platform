package com.dev.mall.search.config;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Enumeration;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 批332（翻 D27）：热搜去重的「客户端标识」从**只取对端地址**升级为「对端 ∈ 可信集时取 `X-Forwarded-For` 末跳」。
 *
 * <p>D27 当年的证伪读数仍然成立（SCG 4.3.4 对客户端自带的 XFF 既不追加也不清洗 ⇒ 采信末跳 = 让攻击者自选去重桶），
 * 但它的**前置已被 D101 启用路径 b 兑现**：批329 起网关有 `ForwardedHeadersSanitizer`（丢弃客户端携带的 XFF、
 * 改写为**本跳看到的真实对端**，order=1 在内置 `XForwardedHeadersFilter` 之后 ⇒ 改写是最终值）。
 * 于是经网关到达本服务时：`peer` = 网关地址、`X-Forwarded-For` = 网关眼中的真实客户端（单一值）。
 *
 * <p>口径与 `mall-admin` 的 `AdminRequestOriginParser`（批325）**逐条同形**：
 * <ul>
 *   <li>对端 ∈ `mall.security.trusted-proxies`（逗号分隔、精确匹配）⇒ 取 XFF **末跳**；</li>
 *   <li>对端 ∉ 可信集 / 无 XFF / 末跳不是 IP 字面量 ⇒ **忽略 XFF**、退回对端地址（伪造头进不了桶键）；</li>
 *   <li>缺省（键未配 / 空串）⇒ 可信集为空 ⇒ **恒取对端地址**，与翻面前逐字相同（未迁移部署零行为变化）。</li>
 * </ul>
 *
 * <p>🔴 两处刻意不共享代码：`looksLikeIpLiteral` 与末跳解析在 admin 侧已有一份同形实现，
 * 提到 `mall-common` 会牵动全部下游工件（§5 的 install 纪律）却只省十几行 ⇒ 本份是**平行的第二份**，
 * 改口径要两处同改。
 *
 * <p>⚠️ 桶键基数：本类返回值直接拼进 Redis 键（`…:dedup:<ip>:<词>` 与 `…:dedup:quota:<ip>`，
 * 见 `SearchHotwordServiceImpl`）⇒ 落字校验的目的就是"别把任意字符串做成键"。
 */
@Component
public class SearchClientIpResolver {

    private static final Logger LOGGER = LoggerFactory.getLogger(SearchClientIpResolver.class);

    /** 桶键里的 IP 段长度上限：IPv6 文本最长 45；再长的一律当垃圾退回对端。 */
    private static final int MAX_IP_LEN = 45;

    private final Set<String> trustedProxies;

    public SearchClientIpResolver(@Value("${mall.security.trusted-proxies:}") String trustedProxies) {
        this.trustedProxies = Arrays.stream(trustedProxies.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    public String resolveClientIp(HttpServletRequest request) {
        String peer = request.getRemoteAddr();
        // 🔴 批325 实测（C2）：`getHeader()` 只回**第一行**多值头 ⇒ 必须枚举全部 XFF 行再拼链。
        //    净化器改写后通常只有一行，但直连/多层代理形态下会是多行，取首行等于把伪造头当末跳。
        Enumeration<String> all = request.getHeaders("X-Forwarded-For");
        StringBuilder chain = new StringBuilder();
        while (all.hasMoreElements()) {
            String v = all.nextElement();
            if (v != null && !v.isBlank()) {
                if (chain.length() > 0) {
                    chain.append(',');
                }
                chain.append(v);
            }
        }
        String clientIp = resolve(peer, chain.length() == 0 ? null : chain.toString());
        // 安全判定留痕（DEBUG）：搜索口不低频，故只在 DEBUG 记；⛔ 不打关键词以外的业务字段。
        LOGGER.debug("search-client-ip peer={} xff={} ⇒ {}", peer, chain, clientIp);
        return clientIp;
    }

    /** 包内可见：给单测直接喂 (peer, xff) 对，不必起 HTTP。 */
    String resolve(String peer, String xffHeader) {
        if (peer == null || !trustedProxies.contains(peer)) {
            return peer;                       // 对端不可信 ⇒ XFF 一概不采信（D27 口径）
        }
        if (xffHeader == null || xffHeader.isBlank()) {
            return peer;
        }
        String last = null;
        for (String hop : xffHeader.split(",")) {
            String t = hop.trim();
            if (!t.isEmpty()) {
                last = t;
            }
        }
        return looksLikeIpLiteral(last) ? last : peer;
    }

    /**
     * 落字校验：只收 IP 字面量字符集（IPv4/IPv6 文本形态），且不超长。
     * ⛔ 不做完整解析——目的是"别把任意字符串做成 Redis 键"，不是做 IP 校验器；
     * 真正的 IP 合法性由网关净化器写入的真实对端保证。
     */
    static boolean looksLikeIpLiteral(String s) {
        if (s == null || s.isEmpty() || s.length() > MAX_IP_LEN) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
                    || c == '.' || c == ':' || c == '%';   // %zone（IPv6 link-local）留着，仍属字面量
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
