package com.dev.mall.search.domain;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * {@code GET /aiSearch} 的返回体（M4 A2 · 判据⑤-5）。
 *
 * <p><b>为什么形状是这样</b>：这个接口的契约是「<b>永不 5xx</b>」——AI 那一侧任何不可用
 * （票没带 / mall-ai 连不上 / ES 或 embedding 挂 / 未配检索能力）都必须**回落本机 BM25**并
 * 在响应头给出 {@code X-AI-Fallback: true}，而不是把搜索页打成错误页。所以
 * {@code fallback} 与 {@code reason} 是一等字段，调用方（搜索页）据此就地换成普通搜索结果。
 *
 * <p>{@code list} 与 {@code hits} 的分工：{@code hits} 是 mall-ai 的原始命中（{@code id}+RRF 分），
 * 任何语料面都有；{@code list} 只在 {@code corpus=product} 时按命中顺序展开成商品，其他面恒为空
 * （faq/comment 的 id 展开不属本批，⛔ 不拿商品去顶）。
 */
@Schema(title = "AiSearchResult", description = "AI 检索结果（含降级标记）")
public class AiSearchResult {

    @Schema(title = "fallback", description = "true = 未走 AI 路径，list 是本机 BM25 的结果")
    private boolean fallback;

    @Schema(title = "reason", description = "fallback=true 时的原因；AI 路径成功时为 null。取值见 docs/api/search.md §8")
    private String reason;

    @Schema(title = "traceId", description = "mall-ai 生成的关联键（回落时也尽量带上，便于对账）")
    private String traceId;

    @Schema(title = "corpus", description = "实际检索的语料面")
    private String corpus;

    @Schema(title = "hits", description = "mall-ai 原始命中（RRF 分）；fallback=true 时为空数组")
    private List<AiHit> hits;

    /**
     * corpus=product 时按命中顺序展开的商品。🔴 元素的实际类型是 {@link EsProductVO}
     * （多带一个 {@code highlightName}）—— 与 {@code /esProduct/search} 同一套做法：
     * 高亮只回填到 VO、不污染 {@code @Document} 实体，靠 Jackson 按**运行期类型**序列化把它带出去。
     * 声明成 {@code List<EsProduct>} 是为了让 AI 路径与回落路径能共用这一个字段
     * （回落那条走的是 {@code Page<EsProduct>}，里面装的也是 VO）。
     */
    @Schema(title = "list", description = "corpus=product 时按命中顺序展开的商品（含 highlightName，与 /esProduct/search 同构）")
    private List<EsProduct> list;

    @Schema(title = "total", description = "本条路径命中的总条数（AI 路径 = hits 条数；回落 = BM25 的 total）")
    private long total;

    private int pageNum;

    private int pageSize;

    public boolean isFallback() {
        return fallback;
    }

    public void setFallback(boolean fallback) {
        this.fallback = fallback;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getTraceId() {
        return traceId;
    }

    public void setTraceId(String traceId) {
        this.traceId = traceId;
    }

    public String getCorpus() {
        return corpus;
    }

    public void setCorpus(String corpus) {
        this.corpus = corpus;
    }

    public List<AiHit> getHits() {
        return hits;
    }

    public void setHits(List<AiHit> hits) {
        this.hits = hits;
    }

    public List<EsProduct> getList() {
        return list;
    }

    public void setList(List<EsProduct> list) {
        this.list = list;
    }

    public long getTotal() {
        return total;
    }

    public void setTotal(long total) {
        this.total = total;
    }

    public int getPageNum() {
        return pageNum;
    }

    public void setPageNum(int pageNum) {
        this.pageNum = pageNum;
    }

    public int getPageSize() {
        return pageSize;
    }

    public void setPageSize(int pageSize) {
        this.pageSize = pageSize;
    }
}
