package com.dev.mall.search.domain;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * AI 检索的一发命中。{@code id} 是哪张面的主键由 {@code corpus} 决定
 * （{@code product} 面是 {@code product_id}，不是 ES 文档 id —— 两者在本仓恰好同值，但别依赖这一点）。
 */
@Schema(title = "AiHit", description = "AI 混合检索的一发命中")
public class AiHit {

    @Schema(title = "id", description = "该语料面主键（product 面 = product_id）")
    private Long id;

    @Schema(title = "score", description = "客户端 RRF 融合分：Σ 1/(k+rank)，只用于排序，不是相似度")
    private Double score;

    public AiHit() {
    }

    public AiHit(Long id, Double score) {
        this.id = id;
        this.score = score;
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Double getScore() {
        return score;
    }

    public void setScore(Double score) {
        this.score = score;
    }
}
