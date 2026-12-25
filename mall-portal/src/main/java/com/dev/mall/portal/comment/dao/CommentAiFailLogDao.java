package com.dev.mall.portal.comment.dao;

import com.dev.mall.portal.comment.dto.CommentAiFailRow;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 评价 AI 分析的失败记录 DAO。表 {@code pms_comment_ai_fail_log}，建表脚本
 * {@code document/sql/upgrade-comment-ai-fail.sql}。
 *
 * <p>契约与 {@code EsSyncFailLogDao} 逐一对应（运维只需要学一套）：
 * <b>一条评价最多一条 PENDING</b>——同一评价反复失败走 {@link #bumpPending} 累加次数，不再插新行。
 * 靠「先 UPDATE，影响 0 行才 INSERT」实现；表上另有唯一键兜底
 * （虚拟列 {@code pending_key = IF(status='PENDING', comment_id, NULL)} + 唯一键 {@code uk_pending_comment}，
 * 见 {@code document/sql/upgrade-comment-ai-fail-unique.sql}）：UPDATE 与 INSERT 之间的并发窗口里，
 * 第二条 INSERT 会撞键——调用方捕获 {@code DuplicateKeyException} 后降级回 {@link #bumpPending}（attempts 累加）。
 *
 * <p><b>这是旁路记录</b>：调用方的每一处写入都必须自己包 try/catch——不能因为写记录失败而把分析结果丢掉，
 * 也不能把异常抛回业务线程。
 */
public interface CommentAiFailLogDao {

    /** 失败记录表是否存在（1/0；查 {@code information_schema.TABLES}，不引用业务表，未建表的旧库上也能安全调用）。
     *  补扫侧靠它做兼容：表不在时不启用封顶参数，SQL 退回不带封顶的旧写法。 */
    int countFailLogTable();

    /** 已有 PENDING 行则累加尝试次数并覆盖失败信息；返回影响行数，0 = 还没有这一行。 */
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

    /** 评价分析成功后调用：把该评价名下所有 PENDING 一并销账（标 RESOLVED，行保留做审计）。 */
    int resolveByComment(@Param("commentId") Long commentId);

    /** 仍待分析的评价 id（按最近一次失败时间倒序去重），供重放端点使用。 */
    List<Long> selectPendingCommentIds(@Param("limit") int limit);

    /** 查询最近的失败记录；status 传 null 表示不限状态。 */
    List<CommentAiFailRow> selectRecent(@Param("status") String status, @Param("limit") int limit);

    /** 按状态统计失败记录数；status 传 null 统计全部。 */
    int countByStatus(@Param("status") String status);
}
