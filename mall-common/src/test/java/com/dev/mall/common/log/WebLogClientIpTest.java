package com.dev.mall.common.log;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批334（翻面）日志面 IP 解析的钉子。形制照 `AdminRequestOriginParserTest`（批325）/ `SearchClientIpResolverTest`（批332）：
 * **三轴一口径** —— 仅当对端 ∈ 可信代理集才取 `X-Forwarded-For` 的**末跳**，否则一律退回对端地址。
 *
 * <p>缺省（可信集空）⇒ 与翻面前（恒 `getRemoteAddr()`）**逐字相同**，前两条钉的就是这个"缺省态"。
 * ⛔ 旧形是「开关一开就取**第一跳**」—— 那个形态把来路交给客户端自填，是本次要翻掉的东西。
 */
class WebLogClientIpTest {

    private static MockHttpServletRequest req(String peer, String xff) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/mall-portal/sso/login");
        r.setRemoteAddr(peer);
        if (xff != null) {
            r.addHeader("X-Forwarded-For", xff);
        }
        return r;
    }

    // ————— 缺省（可信集空）＝ 翻面前行为逐字不变 —————

    @Test
    void defaultConfig_takesThePeerAddress() {
        assertEquals("127.0.0.2", WebLogAspect.resolveClientIp(req("127.0.0.2", null), true, ""));
    }

    @Test
    void defaultConfig_ignoresXff() {
        assertEquals("127.0.0.2", WebLogAspect.resolveClientIp(req("127.0.0.2", "203.0.113.7"), true, ""),
                "⛔ 无可信代理策略时不采信 XFF");
    }

    @Test
    void switchOff_neverReadsXff_evenWithTrustedConfigured() {
        assertEquals("192.168.100.1",
                WebLogAspect.resolveClientIp(req("192.168.100.1", "127.0.0.2"), false, "192.168.100.1"),
                "总开关关着 ⇒ 可信集配了也不读 XFF");
    }

    // ————— 可信代理：对端命中才取末跳 —————

    @Test
    void gatewayPeer_singleValueXff_takesTheRealClient() {
        // 批329 净化器后的真实拓扑：网关把 XFF 改写成**单一值** = 它眼中的真实客户端
        assertEquals("127.0.0.2",
                WebLogAspect.resolveClientIp(req("192.168.100.1", "127.0.0.2"), true, "192.168.100.1"));
    }

    @Test
    void trustedPeer_takesTheLastHop() {
        assertEquals("127.0.0.2",
                WebLogAspect.resolveClientIp(req("192.168.100.1", "10.0.0.9, 127.0.0.2"), true, "192.168.100.1"));
    }

    @Test
    void trustedPeer_takesTheLastNonBlankHop() {
        assertEquals("127.0.0.2",
                WebLogAspect.resolveClientIp(req("192.168.100.1", "10.0.0.9, 127.0.0.2 , "), true, "192.168.100.1"));
    }

    @Test
    void multiLineXffHeaders_enumeratesAllLinesAndTakesTheLast() {
        // 🔴 批325 C2：servlet `getHeader()` 只回**第一行**多值头 ⇒ 用它就是把伪造头当来路。
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/mall-portal/sso/login");
        r.setRemoteAddr("192.168.100.1");
        r.addHeader("X-Forwarded-For", "8.8.8.8");      // 客户端自带（伪造，在前）
        r.addHeader("X-Forwarded-For", "127.0.0.2");    // 代理改写（真值，在后）
        assertEquals("127.0.0.2", WebLogAspect.resolveClientIp(r, true, "192.168.100.1"));
    }

    // ————— 负面：对端不可信 ⇒ 伪造头不许改来路 —————

    @Test
    void untrustedPeer_forgedXffIsIgnored_evenWithTrustedConfigured() {
        assertEquals("127.0.0.3",
                WebLogAspect.resolveClientIp(req("127.0.0.3", "8.8.8.8"), true, "192.168.100.1"),
                "🔴 负面判据：对端不在可信集 ⇒ 伪造 XFF 不许改变日志里的 ip");
    }

    @Test
    void trustedPeer_missingOrBlankXff_fallsBackToPeer() {
        assertEquals("192.168.100.1", WebLogAspect.resolveClientIp(req("192.168.100.1", null), true, "192.168.100.1"));
        assertEquals("192.168.100.1", WebLogAspect.resolveClientIp(req("192.168.100.1", "  "), true, "192.168.100.1"));
    }

    @Test
    void trustedPeer_nonIpLiteralLastHop_fallsBackToPeer() {
        assertEquals("192.168.100.1",
                WebLogAspect.resolveClientIp(req("192.168.100.1", "evil<script>"), true, "192.168.100.1"));
        assertEquals("192.168.100.1",
                WebLogAspect.resolveClientIp(req("192.168.100.1", "a".repeat(60)), true, "192.168.100.1"));
    }

    // ————— 配置解析形态 —————

    @Test
    void trustedListParsesCsvWithSpaces() {
        assertEquals("127.0.0.2",
                WebLogAspect.resolveClientIp(req("127.0.0.9", "127.0.0.2"), true, " 192.168.100.1 , 127.0.0.9 "));
    }

    @Test
    void ipv6LiteralIsAccepted() {
        assertEquals("2001:db8::1",
                WebLogAspect.resolveClientIp(req("192.168.100.1", "2001:db8::1"), true, "192.168.100.1"));
    }

    @Test
    void looksLikeIpLiteral_边界() {
        assertTrue(WebLogAspect.looksLikeIpLiteral("2001:db8::1"));
        assertTrue(WebLogAspect.looksLikeIpLiteral("fe80::1%2"));
        assertFalse(WebLogAspect.looksLikeIpLiteral(null));
        assertFalse(WebLogAspect.looksLikeIpLiteral(""));
        assertFalse(WebLogAspect.looksLikeIpLiteral("a".repeat(46)), "IPv6 文本最长 45 ⇒ 46 一律当垃圾");
        assertFalse(WebLogAspect.looksLikeIpLiteral("10.0.0.999g"));
        // ⚠️ 字符集与另两轴逐字相同（0-9a-fA-F . : %）⇒ 带**字母** zone 的 link-local 会被当垃圾退回对端。
        //    这不是缺陷：落字校验的目的只是"别把任意字符串写进 ip 字段"，真要收窄三轴应同改。
        assertFalse(WebLogAspect.looksLikeIpLiteral("fe80::1%eth0"));
    }
}
