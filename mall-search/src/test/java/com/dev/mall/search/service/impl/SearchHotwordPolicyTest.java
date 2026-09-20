package com.dev.mall.search.service.impl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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
}
