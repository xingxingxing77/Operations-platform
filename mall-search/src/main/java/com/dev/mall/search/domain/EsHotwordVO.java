package com.dev.mall.search.domain;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 热搜词返回对象：score 是累计搜索次数，不是时间戳
 */
@Schema(title = "EsHotwordVO", description = "热搜词及其热度")
public class EsHotwordVO {

    @Schema(title = "keyword", description = "归一化后的热搜词")
    private String keyword;

    @Schema(title = "score", description = "累计搜索次数（同一 IP 在去重窗口内只加一次）")
    private Double score;

    public String getKeyword() {
        return keyword;
    }

    public void setKeyword(String keyword) {
        this.keyword = keyword;
    }

    public Double getScore() {
        return score;
    }

    public void setScore(Double score) {
        this.score = score;
    }
}
