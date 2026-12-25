package com.dev.mall.portal.it;

import com.dev.mall.portal.comment.dao.CommentAiFailLogDao;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 评论 AI 失败记录表 {@code pms_comment_ai_fail_log} 的数据库级去重兜底测试：
 * 虚拟列 {@code pending_key}（仅 PENDING 行取 comment_id，其余为 NULL）+ 唯一键 {@code uk_pending_comment}。
 *
 * <p>schema 变更不在共享夹具里做，由本类自行执行 ALTER 并在收尾复原：MySQL 容器是整个 JVM 共用的
 * 单例，schema 变更不能泄漏给其它测试类。执行前先查 {@code information_schema} 判断列/键是否已存在；
 * 只在「本类亲手添加的」情况下才在 {@code @AfterEach} 里删除，不动外部已在位的结构。
 *
 * <p>验证三件事：① 同一 comment 的第二条 PENDING 记录插入时撞唯一键（并发窗口下的数据库兜底）；
 * ② 同一 comment 的 RESOLVED 旧记录与新 PENDING 可并存（RESOLVED 行的虚拟列为 NULL，不参与唯一性），
 * 而两条同时 PENDING 仍被挡；③ 隔离性 —— 其它 comment 的记录不受影响（唯一键按 comment_id 分桶）。
 *
 * <p>本类只验证「数据库确实会挡」这一半；服务层「撞键后回退到 bumpPending」的降级路径
 * 由 {@code CommentAiSweepTest} 覆盖。
 */
@Tag("integration")
@SpringJUnitConfig(GuardSqlTestConfig.class)
class CommentAiFailLogUniqueIT {

    private static final long COMMENT = 958_001L;
    private static final long OTHER = 958_002L;
    private static final long PRODUCT = 27L;

    /** 与 {@code document/sql/upgrade-comment-ai-fail-unique.sql} 中的语句逐字一致（正式变更走同一脚本）。 */
    private static final String ALTER = "ALTER TABLE pms_comment_ai_fail_log"
            + " ADD COLUMN pending_key BIGINT GENERATED ALWAYS AS (IF(status = 'PENDING', comment_id, NULL)) VIRTUAL,"
            + " ADD UNIQUE KEY uk_pending_comment (pending_key)";

    @Autowired
    private CommentAiFailLogDao failLogDao;

    /** 标记列/键是否由本类添加：只有本类添加过的，收尾复原时才会删除（避免误删外部已在位的结构）。 */
    private boolean added;

    private static long columnCount() {
        return MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()"
                        + " AND TABLE_NAME = 'pms_comment_ai_fail_log' AND COLUMN_NAME = 'pending_key'");
    }

    private static long indexCount() {
        return MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()"
                        + " AND TABLE_NAME = 'pms_comment_ai_fail_log' AND INDEX_NAME = 'uk_pending_comment'");
    }

    private static long rows(long commentId, String status) {
        return MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM pms_comment_ai_fail_log"
                + " WHERE comment_id = " + commentId + " AND status = '" + status + "'");
    }

    private void ensureUniqueIndex() {
        if (columnCount() == 0) {
            MallMysqlContainer.update(ALTER);
            added = true;
        }
        // 前置自检：确认列与唯一键真的在位，否则下面测的是一张没有兜底的表
        assertThat(columnCount()).as("pending_key 列必须在位").isEqualTo(1);
        assertThat(indexCount()).as("uk_pending_comment 必须在位").isEqualTo(1);
    }

    @AfterEach
    void removeFixturesAndRevert() {
        MallMysqlContainer.update("DELETE FROM pms_comment_ai_fail_log WHERE comment_id IN ("
                + COMMENT + "," + OTHER + ")");
        if (added) {
            MallMysqlContainer.update(
                    "ALTER TABLE pms_comment_ai_fail_log DROP INDEX uk_pending_comment",
                    "ALTER TABLE pms_comment_ai_fail_log DROP COLUMN pending_key");
            added = false;
            assertThat(columnCount()).as("收尾复原：列必须已删").isZero();
        }
    }

    @Test
    @DisplayName("批323 判据①（甲）：同 comment 第二条 PENDING INSERT ⇒ 撞唯一键（批量级兜底）")
    void secondPendingInsertForTheSameCommentIsRejected() {
        ensureUniqueIndex();
        assertThat(failLogDao.insertFailure(COMMENT, PRODUCT, "transport", "analyze", "第一条", 1)).isEqualTo(1);

        assertThatThrownBy(() -> failLogDao.insertFailure(COMMENT, PRODUCT, "transport", "reanalyze", "第二条", 1))
                .as("第二条 PENDING 必须被 uk_pending_comment 挡住")
                .isInstanceOf(DuplicateKeyException.class);

        assertThat(rows(COMMENT, "PENDING")).as("第一条不受影响").isEqualTo(1);
    }

    @Test
    @DisplayName("批323 判据②（甲·阳性对照）：RESOLVED + 新 PENDING 同 comment 可并存；而两条都 PENDING 仍被挡")
    void resolvedRowDoesNotBlockANewPending() {
        ensureUniqueIndex();
        assertThat(failLogDao.insertFailure(COMMENT, PRODUCT, "transport", "analyze", "第一轮", 1)).isEqualTo(1);
        assertThat(failLogDao.resolveByComment(COMMENT)).isEqualTo(1);

        // 失败被处理（RESOLVED）后再失败：新 PENDING 必须插得进 —— 旧行的虚拟列为 NULL，不参与唯一性
        assertThat(failLogDao.insertFailure(COMMENT, PRODUCT, "transport", "reanalyze", "第二轮", 1)).isEqualTo(1);
        assertThat(rows(COMMENT, "PENDING")).isEqualTo(1);
        assertThat(rows(COMMENT, "RESOLVED")).as("旧行保留做审计，⛔ 没被删").isEqualTo(1);

        // 此刻并存的是一旧一新：再插一条同 comment 的 PENDING 仍应被挡
        assertThatThrownBy(() -> failLogDao.insertFailure(COMMENT, PRODUCT, "transport", "reanalyze", "第三轮", 1))
                .isInstanceOf(DuplicateKeyException.class);
        assertThat(rows(COMMENT, "PENDING")).isEqualTo(1);
    }

    @Test
    @DisplayName("批323 判据③（甲·隔离）：别的 comment 完全不受影响（唯一键按 comment_id 分桶）")
    void anotherCommentIsUnaffected() {
        ensureUniqueIndex();
        assertThat(failLogDao.insertFailure(COMMENT, PRODUCT, "transport", "analyze", "A", 1)).isEqualTo(1);
        assertThat(failLogDao.insertFailure(OTHER, PRODUCT, "transport", "analyze", "B", 1))
                .as("COMMENT 的 PENDING 不许把 OTHER 的 PENDING 一起挡了").isEqualTo(1);
        assertThat(rows(OTHER, "PENDING")).isEqualTo(1);
    }
}
