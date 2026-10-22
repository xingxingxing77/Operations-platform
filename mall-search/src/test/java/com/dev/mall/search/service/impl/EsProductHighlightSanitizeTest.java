package com.dev.mall.search.service.impl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 高亮片段消毒单测（不碰 ES/Redis，随 mvn test 默认可跑）。
 * 这里要验证的不是「样式对不对」，而是「除了我们自己的 em 标签之外，还有没有别的标记能原样到达前端」——
 * C 端 mall-app-web/src/utils/highlight.ts 只做 <em>→<span> 的字符串替换后就把整段交给 rich-text 的 nodes。
 */
class EsProductHighlightSanitizeTest {

    @Test
    void keepsOurOwnHighlightTags() {
        assertEquals("<em>小米</em>手机", EsProductServiceImpl.sanitizeHighlight("<em>小米</em>手机"));
    }

    @Test
    void escapesMarkupComingFromTheStoredProductName() {
        assertEquals("&lt;script&gt;alert(1)&lt;/script&gt;",
                EsProductServiceImpl.sanitizeHighlight("<script>alert(1)</script>"));
        assertEquals("&lt;img src=x onerror=alert(1)&gt;",
                EsProductServiceImpl.sanitizeHighlight("<img src=x onerror=alert(1)>"));
        // 关键词命中与商品名里的标签混在同一段时：自己的 em 留下，别人的 em 形标记被转义
        assertEquals("<em>小米</em>&lt;em onclick=x&gt;",
                EsProductServiceImpl.sanitizeHighlight("<em>小米</em><em onclick=x>"));
    }

    @Test
    void escapesQuotesAndAmpersandsSoAttributesCannotEscape() {
        assertEquals("&quot;a&quot; &amp; &quot;b&quot;", EsProductServiceImpl.sanitizeHighlight("\"a\" & \"b\""));
        assertEquals("&lt;a href=&quot;x&quot;&gt;", EsProductServiceImpl.sanitizeHighlight("<a href=\"x\">"));
    }

    @Test
    void nullStaysNull() {
        assertNull(EsProductServiceImpl.sanitizeHighlight(null));
    }
}
