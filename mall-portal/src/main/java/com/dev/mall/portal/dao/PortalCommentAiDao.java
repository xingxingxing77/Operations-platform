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
     * 覆盖写一条评价的分析结果。`ai_analyze_time` 用库时间（不是应用时钟）。
     * 🔴 **幂等**：按主键 UPDATE，重复分析同一条就是覆盖同一行，不产生重复计数。
     */
    int updateCommentAi(@Param("id") Long id,
                        @Param("sentiment") String sentiment,
                        @Param("aspects") String aspectsJson,
                        @Param("keywords") String keywords,
                        @Param("quality") Integer quality,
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
}
