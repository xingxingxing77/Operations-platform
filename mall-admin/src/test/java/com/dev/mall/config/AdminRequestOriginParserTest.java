package com.dev.mall.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 批317（RL3 第一层）→ 批325（第二层 · 可信代理）：来源解析器的钉子。
 *
 * <p>口径：**仅当对端 ∈ 可信集**才取 `X-Forwarded-For` 的**末跳**；否则忽略 XFF、退回对端（D27 那半）。
 * 缺省空可信集 ⇒ 与批317 行为**逐字相同**（未迁移部署零变化）——
 * 前两条就是批317 的原判据（构造改带参后原样保留：它们现在考的是"缺省态"）。
 */
class AdminRequestOriginParserTest {

    private static AdminRequestOriginParser parser(String trusted) {
        return new AdminRequestOriginParser(trusted);
    }

    private static MockHttpServletRequest req(String peer, String xff) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(peer);
        if (xff != null) {
            r.addHeader("X-Forwarded-For", xff);
        }
        return r;
    }

    // ————— 缺省（空可信集）＝ 批317 行为逐字不变 —————

    @Test
    void defaultConfig_takesThePeerAddress() {
        assertEquals("127.0.0.2", parser("").parseOrigin(req("127.0.0.2", null)));
    }

    @Test
    void defaultConfig_ignoresXff() {
        assertEquals("127.0.0.2", parser("").parseOrigin(req("127.0.0.2", "203.0.113.7")),
                "⛔ D27：无可信代理策略时不采信 XFF");
    }

    // ————— 可信代理：对端命中才取末跳 —————

    @Test
    void trustedPeer_takesTheLastHop() {
        assertEquals("127.0.0.2",
                parser("127.0.0.1").parseOrigin(req("127.0.0.1", "10.0.0.9, 127.0.0.2")));
    }

    @Test
    void trustedPeer_takesTheLastNonBlankHop() {
        assertEquals("127.0.0.2",
                parser("127.0.0.1").parseOrigin(req("127.0.0.1", "10.0.0.9, 127.0.0.2 , ")));
    }

    @Test
    void untrustedPeer_forgedXffIsIgnored_evenWithTrustedConfigured() {
        assertEquals("127.0.0.3", parser("127.0.0.1").parseOrigin(req("127.0.0.3", "8.8.8.8")),
                "🔴 负面判据：对端不在可信集 ⇒ 伪造 XFF 不许改变来源");
    }

    @Test
    void trustedPeer_missingOrBlankXff_fallsBackToPeer() {
        assertEquals("127.0.0.1", parser("127.0.0.1").parseOrigin(req("127.0.0.1", null)));
        assertEquals("127.0.0.1", parser("127.0.0.1").parseOrigin(req("127.0.0.1", "  ")));
    }

    @Test
    void trustedPeer_nonIpLiteralLastHop_fallsBackToPeer() {
        assertEquals("127.0.0.1", parser("127.0.0.1").parseOrigin(req("127.0.0.1", "evil<script>")));
        assertEquals("127.0.0.1", parser("127.0.0.1").parseOrigin(req("127.0.0.1", "a".repeat(60))));
    }

    @Test
    void trustedListParsesCsvWithSpaces() {
        assertEquals("127.0.0.2",
                parser(" 127.0.0.1 , 127.0.0.9 ").parseOrigin(req("127.0.0.9", "127.0.0.2")));
    }

    @Test
    void ipv6LiteralIsAccepted() {
        assertEquals("2001:db8::1", parser("127.0.0.1").parseOrigin(req("127.0.0.1", "2001:db8::1")));
    }
}
