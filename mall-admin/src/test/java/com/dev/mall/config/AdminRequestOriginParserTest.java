package com.dev.mall.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 批317 · RL3 第一层：来源解析器的两条钉子。
 *
 * <p>① 来源 = 对端地址（`limitApp` 的桶键就靠它）；② 🔴 **`X-Forwarded-For` 被刻意忽略** ——
 * 这是决策 **D27** 钉在代码里的形态：未定可信代理策略前采信 XFF = 把限流键交给攻击者。
 */
class AdminRequestOriginParserTest {

    private final AdminRequestOriginParser parser = new AdminRequestOriginParser();

    @Test
    void originIsThePeerAddress() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.2");
        assertEquals("127.0.0.2", parser.parseOrigin(request));
    }

    @Test
    void xForwardedForIsDeliberatelyIgnored() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.2");
        request.addHeader("X-Forwarded-For", "203.0.113.7");
        assertEquals("127.0.0.2", parser.parseOrigin(request),
                "⛔ D27：没有可信代理策略前不采信 XFF");
    }
}
