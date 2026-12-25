package com.dev.mall.portal.comment.dao;

import com.dev.mall.model.PmsComment;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * 商品评价 AI 分析结果的<b>写入口</b>（pms_comment 的 ai_* 列）。MBG 覆盖不到：
 * 这几列是在 MBG 生成之后加的，{@code PmsComment} 模型里没有它们。
 *
 * <p>为什么手写而不是重跑 MBG 生成：重新生成会把既有的 {@code PmsComment} 覆盖成另一份，
 * 连带 {@code PortalCommentDao.xml} 里的手工语句一起变动。
 *
 * <p>全部列允许为空：<b>分析没成功就不写</b>（调用方拿不到分析成功结论时根本不调这里），
 * 所以"这些列是 NULL"和"分析结果是中性"在数据上就是两件事。
 */
public interface PortalCommentAiDao {

    /**
     * 取一条评价用于分析（正文 + 商品名 + 星级）。单独取一次的原因：afterCommit 回调里手上只有 id，
     * 而正文是 BLOB 列、MBG 的 {@code selectByPrimaryKey} 不带正文（要 {@code WithBLOBs} 那个变体）。
     */
    PmsComment selectForAnalysis(@Param("id") Long id);

    /**
     * 终态标记：把"这条评价压根没法分析"（取不到正文）从"从没试过"里分出来。
     *
     * <p>只写 {@code ai_analyze_time}，不碰其余列——沿用 {@code PmsCommentWithAi} 注明的两档语义：
     * 该列为空 = 从没试过（补扫会重试），有值但 {@code ai_sentiment} 为空 = 试过但没结果（终态，不再重试）。
     * 聚合查询要求 {@code ai_aspects IS NOT NULL}，因此这种行不会被当成"分析出来的结果"。
     * 带 {@code AND ai_analyze_time IS NULL} 条件，重复调用是零作用（幂等），
     * 也不会覆盖一次真正分析成功的时间。
     */
    int markAttempt(@Param("id") Long id);

    /**
     * 补扫候选：{@code ai_analyze_time IS NULL} 且已过静默窗口（早于 {@code before}）的
     * 展示中评价（{@code show_status = 1}），id 升序取 {@code limit} 条。
     * 升序即"老数据先补"——否则在持续有新评价流入的库里，失败的评价会被新流量永远挤在后面。
     *
     * <p>{@code maxAttempts} 大于 0 时启用重试封顶：失败记录仍是 PENDING 且尝试次数已达上限的
     * 评价不进候选；为 {@code null} 时不封顶。
     * 调用方负责降级：失败记录表不存在时传 {@code null}，别让 SQL 引用不存在的表。
     */
    List<Long> selectNeverAttemptedIds(@Param("before") java.util.Date before, @Param("limit") int limit,
                                       @Param("maxAttempts") Integer maxAttempts);

    /**
     * 覆盖写一条评价的分析结果。{@code ai_analyze_time} 用数据库时间（不是应用时钟）。
     * <b>幂等</b>：按主键 UPDATE，重复分析同一条就是覆盖同一行，不产生重复计数。
     */
    int updateCommentAi(@Param("id") Long id,
                        @Param("sentiment") String sentiment,
                        @Param("aspects") String aspectsJson,
                        @Param("keywords") String keywords,
                        @Param("quality") Integer quality,
                        @Param("suspicion") String suspicion,
                        @Param("model") String model);

    /**
     * 商品维度聚合的原料：某商品下<b>已分析</b>的评价（id + {@code ai_aspects}）。
     * 聚合在 Java 侧重算而不是在 SQL 里累加——重复分析会覆盖同一条评价，累加就会重复计数。
     */
    List<Map<String, Object>> selectAnalyzedAspectsByProduct(@Param("productId") Long productId);

    /**
     * 商品维度聚合表的 upsert（唯一键 {@code uk_product_aspect(product_id, aspect)}）。
     * {@code sample_count} 写的也是<b>重算后的值</b>（该商品下提到这个维度的评价条数），不是增量。
     */
    int upsertAspectCount(@Param("productId") Long productId,
                          @Param("aspect") String aspect,
                          @Param("positiveCount") int positiveCount,
                          @Param("negativeCount") int negativeCount,
                          @Param("sampleCount") int sampleCount);

    /** 聚合前的清场：把该商品下<b>已经不再出现</b>的维度行删掉（否则旧维度会永远挂在聚合面上）。 */
    int deleteAspectsNotIn(@Param("productId") Long productId, @Param("aspects") List<String> aspects);

    /**
     * AI 摘要的原料之一：某商品的聚合面（表 {@code pms_comment_ai_aspect}，由 {@code recomputeAspects} 维护）。
     * SQL 侧就 LIMIT 50，对应 mall-ai {@code SummaryBody.aspects} 的 {@code max_length}（超了会被整条拒）；
     * 按 {@code sample_count} 降序，让最有话说的维度先进摘要。服务层还有一道防御性截断（两层来源不同，见服务类注释）。
     */
    List<Map<String, Object>> selectAspectRowsForSummary(@Param("productId") Long productId);

    /**
     * 摘要原料之二：该商品<b>已分析</b>的评价条数。mall-ai 侧的最小样本数门槛
     * （{@code analyzedCount < min_comments} 时返回 {@code insufficient-evidence} 且不调用 LLM）
     * 吃的就是这个数，因此 portal 必须与它用同一种统计方式，不许自己另算一套。
     */
    int countAnalyzedComments(@Param("productId") Long productId);
}
