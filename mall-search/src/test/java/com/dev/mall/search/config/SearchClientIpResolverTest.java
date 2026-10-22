package com.dev.mall.search.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 热搜去重所用「客户端标识」解析器（{@link SearchClientIpResolver}）的行为测试。
 *
 * <p>规则：仅当请求对端地址在可信代理列表内，才采信 {@code X-Forwarded-For} 的最后一跳；
 * 否则忽略 XFF，直接用对端地址。可信列表缺省为空时 ⇒ 行为与未启用该解析时（恒取
 * {@code getRemoteAddr()}）完全一致，前两条用例专门锁住这个缺省态。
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

    // ————— 缺省（空可信集）：与启用 XFF 解析前的行为完全一致 —————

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
        // 网关净化器改写后的真实拓扑：XFF 是单一值，即网关眼中可信的真实客户端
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
        // servlet 的 getHeader() 对多值头只返回第一行；解析必须枚举所有行，否则伪造的头会被当成末跳。
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("127.0.0.1");
        r.addHeader("X-Forwarded-For", "8.8.8.8");      // 客户端自带（伪造，在前）
        r.addHeader("X-Forwarded-For", "127.0.0.2");    // 代理追加（真值，在后）
        assertEquals("127.0.0.2", resolver("127.0.0.1").resolveClientIp(r));
    }

    // ————— 负面用例：对端不可信时，伪造头不得影响去重所用的客户端标识 —————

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
