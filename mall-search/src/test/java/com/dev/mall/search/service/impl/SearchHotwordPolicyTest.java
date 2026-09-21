package com.dev.mall.search.service.impl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 热搜词归一化规则单测（不碰 Redis，随 mvn test 默认可跑）。
 * 归一化决定 ZSET 的 member 基数，长度上限是防刷的第一道闸。
 */
class SearchHotwordPolicyTest {

    @Test
    void trimsSurroundingWhitespace() {
        assertEquals("小米手机", SearchHotwordServiceImpl.normalize("  小米手机\t"));
    }

    @Test
    void collapsesInnerWhitespaceToSingleSpace() {
        assertEquals("小米 手机", SearchHotwordServiceImpl.normalize("小米   \t 手机"));
    }

    @Test
    void blankAndNullAreRejected() {
        assertNull(SearchHotwordServiceImpl.normalize(null));
        assertNull(SearchHotwordServiceImpl.normalize(""));
        assertNull(SearchHotwordServiceImpl.normalize("   "));
    }

    @Test
    void overLengthKeywordIsRejected() {
        String atLimit = "a".repeat(SearchHotwordServiceImpl.MAX_KEYWORD_LENGTH);
        String overLimit = "a".repeat(SearchHotwordServiceImpl.MAX_KEYWORD_LENGTH + 1);
        assertEquals(atLimit, SearchHotwordServiceImpl.normalize(atLimit));
        assertNull(SearchHotwordServiceImpl.normalize(overLimit));
    }

    @Test
    void markupAndUrlShapesAreRejected() {
        // 这些词会被 hotwords 接口原样吐给所有访客的前端，且 C 端把结果塞进 rich-text 的 nodes
        assertNull(SearchHotwordServiceImpl.normalize("<em>小米</em>"));
        assertNull(SearchHotwordServiceImpl.normalize("<img src=x onerror=alert(1)>"));
        assertNull(SearchHotwordServiceImpl.normalize("https://evil.example.com"));
        assertNull(SearchHotwordServiceImpl.normalize("javascript:alert(1)"));
        assertNull(SearchHotwordServiceImpl.normalize("商品\t换行\u0000符"));
        assertNull(SearchHotwordServiceImpl.normalize("C:\\uploads\\x.html"));
        // 边界照实写：正斜杠不拒（「iPhone 15/16」这类正常检索词会有），拒的是能改变解析形态的字符
        assertEquals("a/b/c.html", SearchHotwordServiceImpl.normalize("a/b/c.html"));
        // 正常带中英数与空格的词必须仍然通过，别把过滤做成误杀
        assertEquals("iphone 15 手机", SearchHotwordServiceImpl.normalize("iphone 15 手机"));
        assertEquals("小米-15", SearchHotwordServiceImpl.normalize("小米-15"));
    }

    @Test
    void blocklistMatchesByContains() {
        SearchHotwordServiceImpl service = newWithBlocklist("代购,翻墙,xxx");
        assertTrue(service.isBlocked("我要找代购"));
        assertTrue(service.isBlocked("XXX 软件"));
        assertFalse(service.isBlocked("小米手机"));
        // 空黑名单时不应拒任何词
        assertFalse(newWithBlocklist("").isBlocked("我要找代购"));
    }

    private SearchHotwordServiceImpl newWithBlocklist(String blocklist) {
        return new SearchHotwordServiceImpl(null, "mall-dev", 1000, 60, 20, blocklist);
    }
}
