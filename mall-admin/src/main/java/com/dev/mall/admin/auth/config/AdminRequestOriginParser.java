package com.dev.mall.admin.auth.config;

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
 * 把 Sentinel 的限流「来源」定义成真实客户端地址，供后台接口（尤其登录口）按客户端分桶限流。
 *
 * <p>只取对端地址（{@code getRemoteAddr()}）在直连场景下是正确的，但经网关时对端恒为
 * 网关地址，全部流量会落进同一个桶（一个攻击者打满 = 全员被挡）。因此在「可信代理」
 * 前提下恢复每客户端粒度：
 * <ul>
 *   <li>对端属于 {@code mall.security.trusted-proxies}（逗号分隔，精确匹配）时，
 *       取 {@code X-Forwarded-For} 的末跳作为来源（网关把真实对端追加在末位）；</li>
 *   <li>对端不在可信集、没有 XFF、或末跳不是 IP 字面量时，忽略 XFF、退回对端地址
 *       （伪造的头因此到不了分桶键）。</li>
 * </ul>
 *
 * <p>缺省（{@code mall.security.trusted-proxies} 未配置或为空）时可信集为空，
 * 恒取对端地址，与未引入本类的行为完全一致，已有部署零行为变化。
 *
 * <p>本机开发拓扑里网关与直连客户端同在回环网段，配置 {@code 127.0.0.1} 后二者不可区分
 * （开发环境只能这样测）；生产环境网关与客户端在不同主机，天然可分。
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
        // 安全判定留痕（DEBUG）：登录频率低，这一行是限流分桶的审计轨迹，不打凭据类字段。
        LOGGER.debug("login-origin peer={} xff={} ⇒ {}", peer, chain, origin);
        return origin;
    }

    /**
     * 与 {@link #parseOrigin} 解析结果相同、但不打 DEBUG 留痕，供登录限流器使用：
     * 限流器的 ip 维度要在同一个请求里再取一次来源，走 {@link #parseOrigin} 会每请求
     * 多打一条 DEBUG。两者的结果必须一致，否则会出现「挡的是 A、日志记的是 B」。
     */
    public String clientIp(HttpServletRequest request) {
        return resolve(request.getRemoteAddr(), xffChain(request));
    }

    /** 网关追加 XFF 时它可能以多行头到达——servlet 的 {@code getHeader()} 只回第一行，
     *  直接用它会把伪造头当成末跳；必须枚举全部 XFF 行再拼成完整链条。 */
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
            return peer;                       // 对端不可信，XFF 一概不采信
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
     * IP 字面量校验：只接受 IP 文本形态的字符集（IPv4/IPv6），且不超长。
     * 不做完整解析——目的是不把任意字符串做成桶键（节点基数失控 / 注入形状），
     * 而不是做 IP 合法性校验；真正的 IP 合法性由可信网关追加的真实对端保证。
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
