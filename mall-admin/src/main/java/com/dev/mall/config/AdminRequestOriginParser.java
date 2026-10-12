package com.dev.mall.config;

import com.alibaba.csp.sentinel.adapter.spring.webmvc_v6x.callback.RequestOriginParser;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 批317（RL3 第一层）→ 批325（第二层 · 可信代理）：把 Sentinel 的「来源」定义成**真实客户端**。
 *
 * <p>第一层（批317）来源 = 对端地址（`getRemoteAddr()`）—— 直连场景下正确，但经网关时对端恒为**网关地址**，
 * 全部流量落同一个桶（一个攻击者打满 = 全员被挡的自伤面）。本层在**可信代理**前提下恢复每客户端粒度：
 * <ul>
 *   <li>对端 <b>∈<b> `mall.security.trusted-proxies`（逗号分隔，精确匹配）⇒ 取 `X-Forwarded-For` 的**末跳**
 *       作为来源（网关把真实对端**追加在末位**，实测语义见批325 日志 / D101）；</li>
 *   <li>对端 <b>∉<b> 可信集 / 没有 XFF / 末跳不是 IP 字面量 ⇒ **忽略 XFF**、退回对端地址
 *       （伪造头到不了桶键；⛔ 这是负面判据钉死的那一半，D27 的同一条口径）。</li>
 * </ul>
 *
 * <p>🔴 缺省（`mall.security.trusted-proxies` 未配 / 空串）⇒ 可信集为空 ⇒ **恒取对端地址**，
 * 与批317 行为逐字相同（未迁移部署零行为变化）。
 *
 * <p>⚠️ 本机 dev 拓扑的特殊性：网关与直连客户端同在回环网段 ⇒ 配 `127.0.0.1` 后二者不可区分
 * （dev 只能这样测；生产网关与客户端在不同主机，天然可分）。负面判据在 dev 用 **127.0.0.2/.3 直连**取证。
 */
@Component
public class AdminRequestOriginParser implements RequestOriginParser {

    private static final Logger LOGGER = LoggerFactory.getLogger(AdminRequestOriginParser.class);

    /** 桶键（Sentinel origin node 名）长度上限：IPv6 文本最长 45；再长的一律当垃圾退回对端。 */
    private static final int MAX_ORIGIN_LEN = 45;

    private final Set<String> trustedProxies;

    public AdminRequestOriginParser(@Value("${mall.security.trusted-proxies:}") String trustedProxies) {
        this.trustedProxies = Arrays.stream(trustedProxies.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public String parseOrigin(HttpServletRequest request) {
        String peer = request.getRemoteAddr();
        String chain = xffChain(request);
        String origin = resolve(peer, chain);
        // 安全判定留痕（DEBUG）：登录口低频，这一行是限流分桶的审计轨迹；⛔ 不打凭据类字段。
        LOGGER.debug("login-origin peer={} xff={} ⇒ {}", peer, chain, origin);
        return origin;
    }

    /**
     * 批334：**不带留痕的同一口径解析**，给登录限流器用 —— 限流器的 ip 维要在同一个请求里再要一次
     * 这个值，走 {@link #parseOrigin} 会每请求多打一条 DEBUG。⛔ 两者必须**同口径**：限流分桶的 ip 维
     * 与 Sentinel 来源轴用的是同一个"真实客户端"，分开了就会出现"挡的是 A、日志记的是 B"。
     */
    public String clientIp(HttpServletRequest request) {
        return resolve(request.getRemoteAddr(), xffChain(request));
    }

    /** 🔴 批325 实测（C2）：网关追加以**多行头**到达 —— servlet `getHeader()` 只回第一行，
     *    直接用它等于把伪造头当末跳。⇒ 必须枚举**全部** XFF 行再拼链（与代理链的语义一致）。 */
    private static String xffChain(HttpServletRequest request) {
        java.util.Enumeration<String> all = request.getHeaders("X-Forwarded-For");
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
        return chain.length() == 0 ? null : chain.toString();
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
     * ⛔ 不做完整解析——目的是"别把任意字符串做成桶键"（节点基数失控 / 注入形状），
     * 不是做 IP 校验器；真正的 IP 合法性由网关侧追加的真实对端保证。
     */
    static boolean looksLikeIpLiteral(String s) {
        if (s == null || s.isEmpty() || s.length() > MAX_ORIGIN_LEN) {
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
