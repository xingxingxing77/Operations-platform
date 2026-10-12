package com.dev.mall.portal.dao;

import com.dev.mall.model.PmsComment;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * A5 评价分析结果的**写口**（MBG 覆盖不到：T-54 那六列是在 MBG 生成之后加的，`PmsComment` 模型里没有它们）。
 *
 * <p>为什么手写而不是重跑 MBG：`docs/database/schema-changes.md` 的约定 —— 后加列走手写 SQL，
 * 重生成会把既有的 `PmsComment` 覆盖成另一份，连带 `PortalCommentDao.xml` 里的手工语句一起动。
 *
 * <p>⛔ 全列可空：**分析没成功就不写**（调用方拿不到 `analyzed=true` 时根本不调这里），
 * 所以"六列是 NULL"和"分析结果是中性"在数据上就是两件事。
 */
public interface PortalCommentAiDao {

    /**
     * 取一条评价用于分析（正文 + 商品名 + 星）。为什么要单独取一次：`afterCommit` 里手上只有 id，
     * 而正文是 BLOB 列、MBG 的 `selectByPrimaryKey` 不带正文（要 `WithBLOBs` 那个变体）。
     */
    PmsComment selectForAnalysis(@Param("id") Long id);

    /**
     * 批166 · **终态盖章**：把"这条评价压根没法分析"（取不到正文）从"从没试过"里分出来。
     *
     * <p>🔴 只盖 `ai_analyze_time`、⛔ 不碰其余五列 —— 沿用 `PmsCommentWithAi.java:16-17` 已写下的两档语义：
     * 空 = 从没试过（补扫会重试），有值但 `ai_sentiment` 空 = 试过但没结果（终态，不再重试）。
     * 聚合口要求 `ai_aspects IS NOT NULL` ⇒ 这种行不会被当成"分析出来的结果"。
     * 带 `AND ai_analyze_time IS NULL` ⇒ 重复调用是零作用（幂等），也不会覆盖一次真正分析成功的时间。
     */
    int markAttempt(@Param("id") Long id);

    /**
     * 批166 · 补扫候选：`ai_analyze_time IS NULL` 且已过静默窗口（`before`）的**展示中**评价（`show_status = 1`），id 升序取 `limit` 条。
     * 🔴 老账先补（升序）—— 否则一条持续有流量的库里，失败的评价会被新流量永远挤在后面。
     *
     * <p>批323 乙 · `maxAttempts`：>0 = 重试封顶 —— 名下失败账还欠着（PENDING）且 `attempts >= maxAttempts` 的评价不进候选；
     * `null` = 不封顶（SQL 与批166 逐字相同）。⚠️ 调用方负责 fail-open（表不在时传 null，别让 SQL 引用不存在的表）。
     */
    List<Long> selectNeverAttemptedIds(@Param("before") java.util.Date before, @Param("limit") int limit,
                                       @Param("maxAttempts") Integer maxAttempts);

    /**
     * 覆盖写一条评价的分析结果。`ai_analyze_time` 用库时间（不是应用时钟）。
     * 🔴 **幂等**：按主键 UPDATE，重复分析同一条就是覆盖同一行，不产生重复计数。
     */
    int updateCommentAi(@Param("id") Long id,
                        @Param("sentiment") String sentiment,
                        @Param("aspects") String aspectsJson,
                        @Param("keywords") String keywords,
                        @Param("quality") Integer quality,
                        @Param("suspicion") String suspicion,
                        @Param("model") String model);

    /**
     * 商品维度聚合的原料：某商品下**已分析**的评价（id + `ai_aspects`）。
     * 聚合在 Java 侧重算而不是 SQL 累加 —— 重复分析会覆盖同一条，累加就会重复计数。
     */
    List<Map<String, Object>> selectAnalyzedAspectsByProduct(@Param("productId") Long productId);

    /**
     * 聚合面的 upsert（`uk_product_aspect(product_id, aspect)`）。
     * `sample_count` 也是**重算后的值**（该商品下提到这个 aspect 的评价条数），不是增量。
     */
    int upsertAspectCount(@Param("productId") Long productId,
                          @Param("aspect") String aspect,
                          @Param("positiveCount") int positiveCount,
                          @Param("negativeCount") int negativeCount,
                          @Param("sampleCount") int sampleCount);

    /** 聚合前的清场：把该商品下**已经不再出现**的 aspect 行删掉（否则旧 aspect 会永远挂在聚合面上）。 */
    int deleteAspectsNotIn(@Param("productId") Long productId, @Param("aspects") List<String> aspects);

    /**
     * 批177 · A5 摘要的原料之一：某商品的聚合面（`pms_comment_ai_aspect`，由 {@code recomputeAspects} 维护）。
     * ⛔ SQL 侧就 LIMIT 50 = mall-ai `SummaryBody.aspects` 的 `max_length`（超了会被整条拒）；
     * 按 `sample_count` 降序 ⇒ 最有话说的维度先进摘要。服务层还有一道防御性截断（双层不同源，见服务注释）。
     */
    List<Map<String, Object>> selectAspectRowsForSummary(@Param("productId") Long productId);

    /**
     * 批177 · 摘要原料之二：该商品**已分析**的评价条数。mall-ai 的 N=3 门槛
     * （`summary.py:88`，`analyzedCount < min_comments` ⇒ `insufficient-evidence` 且零 LLM）吃的
     * 就是这个数 ⇒ portal 必须同口径，⛔ 不许自己另算一套。
     */
    int countAnalyzedComments(@Param("productId") Long productId);
}
