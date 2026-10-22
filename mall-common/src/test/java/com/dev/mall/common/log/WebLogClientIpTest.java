package com.dev.mall.common.log;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Web 日志客户端 IP 解析（{@link WebLogAspect#resolveClientIp}）的行为钉子，与
 * {@code AdminRequestOriginParserTest}、{@code SearchClientIpResolverTest} 三处采用同一套规则：
 * 仅当请求对端地址在可信代理列表内才采信 {@code X-Forwarded-For} 并取其最后一跳，否则一律退回对端地址。
 *
 * <p>可信代理列表为空（缺省配置）时行为等价于恒取 {@code getRemoteAddr()}，前两个用例钉的就是缺省态。
 * 刻意不采用"开关一开就取第一跳"的旧实现：XFF 可由客户端任意自填，取第一跳等于把来路交给伪造者。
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

    // ————— 缺省：可信代理列表为空 —— 行为等同恒取对端地址 —————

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
        // 网关净化后的真实拓扑：网关把 XFF 改写成单一值 = 它眼中的真实客户端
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
        // servlet 的 getHeader() 只返回多值头的第一行 ⇒ 用它读 XFF 会把伪造的头当来路。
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
        // 字符集与另两处同规则实现逐字相同（0-9a-fA-F . : %）⇒ 带字母 zone 的 link-local 会被当垃圾退回对端。
        //    这不是缺陷：该字符校验的目的只是"别把任意字符串写进 ip 字段"；要收窄字符集应三处同步修改。
        assertFalse(WebLogAspect.looksLikeIpLiteral("fe80::1%eth0"));
    }
}
