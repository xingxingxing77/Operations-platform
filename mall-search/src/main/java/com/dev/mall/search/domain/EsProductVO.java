package com.dev.mall.search.domain;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 搜索商品返回对象：在文档实体之外携带高亮片段，避免把高亮字段写进 @Document 实体
 */
@Schema(title = "EsProductVO", description = "搜索商品及其高亮名称")
public class EsProductVO extends EsProduct {
    private static final long serialVersionUID = 1L;

    @Schema(title = "highlightName", description = "商品名称的高亮片段，含 <em> 标签，前端需用 rich-text 渲染")
    private String highlightName;

    public String getHighlightName() {
        return highlightName;
    }

    public void setHighlightName(String highlightName) {
        this.highlightName = highlightName;
    }
}
