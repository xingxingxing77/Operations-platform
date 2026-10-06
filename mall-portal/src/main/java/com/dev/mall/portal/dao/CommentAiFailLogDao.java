package com.dev.mall.portal.dao;

import com.dev.mall.portal.dto.CommentAiFailRow;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 评价 AI 分析的失败账（批165 变更单 · 批200 落码）。表 {@code pms_comment_ai_fail_log} 由
 * {@code document/sql/upgrade-comment-ai-fail.sql} 建（云机 dev 库已于 2026-10-06 执行）。
 *
 * <p>口径与 {@code EsSyncFailLogDao} <b>逐一对应</b>（运维只需要学一套）：
 * <b>一条评价最多一条 PENDING</b> —— 同一评价反复失败走 {@link #bumpPending} 累加次数，不再插新行。
 * 靠「先 UPDATE，影响 0 行才 INSERT」实现，没有唯一键（并发极端情况可能两行，重放按 DISTINCT 取，无害）。
 *
 * <p>🔴 <b>这是旁账</b>：调用方的每一处写入都必须自己包 try/catch —— ⛔ 不许因为写账失败而把分析结果丢掉，
 * 也不许把异常抛回业务线程。
 */
public interface CommentAiFailLogDao {

    /** 已有 PENDING 行则累加尝试次数并覆盖失败读数；返回影响行数，0 = 还没有这一行。 */
    int bumpPending(@Param("commentId") Long commentId,
                    @Param("failReason") String failReason,
                    @Param("attemptedAction") String attemptedAction,
                    @Param("lastError") String lastError,
                    @Param("attempts") int attempts);

    /** 第一次失败：新开一条 PENDING。 */
    int insertFailure(@Param("commentId") Long commentId,
                      @Param("productId") Long productId,
                      @Param("failReason") String failReason,
                      @Param("attemptedAction") String attemptedAction,
                      @Param("lastError") String lastError,
                      @Param("attempts") int attempts);

    /** 这条评价分析成功了 ⇒ 它名下所有 PENDING 一并销账（标 RESOLVED，行保留做审计）。 */
    int resolveByComment(@Param("commentId") Long commentId);

    /** 还欠着分析的评价 id（按最近一次失败倒序去重），给重放端点用。 */
    List<Long> selectPendingCommentIds(@Param("limit") int limit);

    /** 失败账本身；status 传 null = 不限状态取最近 limit 条。 */
    List<CommentAiFailRow> selectRecent(@Param("status") String status, @Param("limit") int limit);

    int countByStatus(@Param("status") String status);
}
