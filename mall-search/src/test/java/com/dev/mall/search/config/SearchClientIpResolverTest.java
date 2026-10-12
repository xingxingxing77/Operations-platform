package com.dev.mall.search.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 批332（翻 D27）：热搜去重「客户端标识」解析器的钉子。形制照 `AdminRequestOriginParserTest`（批325）。
 *
 * <p>口径：**仅当对端 ∈ 可信集**才取 `X-Forwarded-For` 的**末跳**；否则忽略 XFF、退回对端。
 * 缺省空可信集 ⇒ 与翻面前（恒 `getRemoteAddr()`）**逐字相同** —— 前两条考的就是这个"缺省态"，
 * 它们是未迁移部署零行为变化的唯一凭据。
 */
class SearchClientIpResolverTest {

    private static SearchClientIpResolver resolver(String trusted) {
        return new SearchClientIpResolver(trusted);
    }

    private static MockHttpServletRequest req(String peer, String xff) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(peer);
        if (xff != null) {
            r.addHeader("X-Forwarded-For", xff);
        }
        return r;
    }

    // ————— 缺省（空可信集）＝ 翻面前行为逐字不变 —————

    @Test
    void defaultConfig_takesThePeerAddress() {
        assertEquals("127.0.0.2", resolver("").resolveClientIp(req("127.0.0.2", null)));
    }

    @Test
    void defaultConfig_ignoresXff() {
        assertEquals("127.0.0.2", resolver("").resolveClientIp(req("127.0.0.2", "203.0.113.7")),
                "⛔ D27：无可信代理策略时不采信 XFF");
    }

    // ————— 可信代理：对端命中才取末跳 —————

    @Test
    void gatewayPeer_singleValueXff_takesTheRealClient() {
        // 批329 净化器后的真实拓扑：网关改写 XFF 为**单一值** = 它眼中的真实客户端
        assertEquals("127.0.0.2",
                resolver("192.168.100.1").resolveClientIp(req("192.168.100.1", "127.0.0.2")));
    }

    @Test
    void trustedPeer_takesTheLastHop() {
        assertEquals("127.0.0.2",
                resolver("127.0.0.1").resolveClientIp(req("127.0.0.1", "10.0.0.9, 127.0.0.2")));
    }

    @Test
    void trustedPeer_takesTheLastNonBlankHop() {
        assertEquals("127.0.0.2",
                resolver("127.0.0.1").resolveClientIp(req("127.0.0.1", "10.0.0.9, 127.0.0.2 , ")));
    }

    @Test
    void multiLineXffHeaders_enumeratesAllLinesAndTakesTheLast() {
        // 🔴 批325 C2：servlet `getHeader()` 只回**第一行**多值头 ⇒ 用它就是把伪造头当末跳。
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("127.0.0.1");
        r.addHeader("X-Forwarded-For", "8.8.8.8");      // 客户端自带（伪造，在前）
        r.addHeader("X-Forwarded-For", "127.0.0.2");    // 代理追加（真值，在后）
        assertEquals("127.0.0.2", resolver("127.0.0.1").resolveClientIp(r));
    }

    // ————— 负面：对端不可信 ⇒ 伪造头不许改变桶键 —————

    @Test
    void untrustedPeer_forgedXffIsIgnored_evenWithTrustedConfigured() {
        assertEquals("127.0.0.3", resolver("127.0.0.1").resolveClientIp(req("127.0.0.3", "8.8.8.8")),
                "🔴 负面判据：对端不在可信集 ⇒ 伪造 XFF 不许改变去重桶键");
    }

    @Test
    void trustedPeer_missingOrBlankXff_fallsBackToPeer() {
        assertEquals("127.0.0.1", resolver("127.0.0.1").resolveClientIp(req("127.0.0.1", null)));
        assertEquals("127.0.0.1", resolver("127.0.0.1").resolveClientIp(req("127.0.0.1", "  ")));
    }

    @Test
    void trustedPeer_nonIpLiteralLastHop_fallsBackToPeer() {
        assertEquals("127.0.0.1", resolver("127.0.0.1").resolveClientIp(req("127.0.0.1", "evil<script>")));
        assertEquals("127.0.0.1", resolver("127.0.0.1").resolveClientIp(req("127.0.0.1", "a".repeat(60))));
    }

    // ————— 配置解析形态 —————

    @Test
    void trustedListParsesCsvWithSpaces() {
        assertEquals("127.0.0.2",
                resolver(" 127.0.0.1 , 127.0.0.9 ").resolveClientIp(req("127.0.0.9", "127.0.0.2")));
    }

    @Test
    void ipv6LiteralIsAccepted() {
        assertEquals("2001:db8::1", resolver("127.0.0.1").resolveClientIp(req("127.0.0.1", "2001:db8::1")));
    }
}
