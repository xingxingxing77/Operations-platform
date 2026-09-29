package com.dev.mall.dao;

import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * 商品维度的评价分析聚合**只读**口（T-55 的 `pms_comment_ai_aspect`），给后台面板（FA4）看 pros/cons。
 *
 * <p>为什么手写而不是用 MBG：这张表是 A5 后加的（`docs/database/schema-changes.md` 第 12 行），
 * `mall-mbg` 生成时它还不存在 ⇒ 没有模型、没有 Example、没有 Mapper。
 *
 * <p>写侧只有一条路径：mall-portal 的 {@code CommentAiService.recomputeAspects} 按商品**重算**后 upsert。
 */
public interface PmsCommentAiAspectDao {

    /**
     * 某商品下的全部 aspect 计数。🔴 必须显式起别名：结果走 `resultType=java.util.Map`，
     * 键名直接取列标签 —— 依赖下划线转驼峰的话在两张服务的配置上行为不一致（本轮前一处已栽过）。
     */
    List<Map<String, Object>> selectByProduct(@Param("productId") Long productId);
}
