package com.dev.mall.admin.auth.config;

import com.dev.mall.admin.auth.config.AdminRequestOriginParser;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 请求来源解析器的行为测试，覆盖可信代理两层规则。
 *
 * <p>规则：只有对端地址属于可信代理集合时，才取 {@code X-Forwarded-For} 的末跳；
 * 否则忽略该头，直接使用对端地址。
 *
 * <p>可信集合为空时（默认配置）行为与引入可信代理之前完全一致，未迁移的部署不受影响，
 * 前两条用例验证的就是这个默认态。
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

    // ————— 默认配置（可信集为空）：只认对端地址 —————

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
