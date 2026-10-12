package com.dev.mall.portal.it;

import com.dev.mall.portal.dao.CommentAiFailLogDao;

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
 * 批323 甲 · 失败账表的**唯一兜底**（虚拟列 `pending_key` + 唯一键 `uk_pending_comment`）的活体判据。
 *
 * <p>形制照批154（{@code OrderDiscountCouponIT} 的 discount 列）：**ALTER 不进共享夹具**，由本类自跑、
 * `finally` 复原 —— 容器是全 JVM 单例，⛔ 不能把 schema 变更漏给别的类；探 `information_schema`
 * 决定加不加、收尾删不删（只有在"本类加的"那次才删，⛔ 不动别人已在位的库）。
 *
 * <p>钉的三件事：① 同 comment 第二条 PENDING INSERT 撞键（并发窗口的数据库兜底）；
 * ② **阳性对照**——RESOLVED + 新 PENDING 同 comment 可并存（虚拟列 NULL 不互斥），而"两条都 PENDING"仍被挡；
 * ③ 隔离——别的 comment 不受影响（唯一键按 comment_id 分桶）。
 *
 * <p>⚠️ 这不是"防重试'先 UPDATE 0 行才 INSERT'"那条业务路径的替身：那条链的降级（撞键 ⇒ 回 bumpPending）
 * 由 {@code CommentAiSweepTest} 判据⑩ 在服务层钉着，本类只钉**数据库真会挡**这一半。
 */
@Tag("integration")
@SpringJUnitConfig(GuardSqlTestConfig.class)
class CommentAiFailLogUniqueIT {

    private static final long COMMENT = 958_001L;
    private static final long OTHER = 958_002L;
    private static final long PRODUCT = 27L;

    /** 与 {@code document/sql/upgrade-comment-ai-fail-unique.sql} 逐字同形（本机 dev 库已由 D92 四步执行）。 */
    private static final String ALTER = "ALTER TABLE pms_comment_ai_fail_log"
            + " ADD COLUMN pending_key BIGINT GENERATED ALWAYS AS (IF(status = 'PENDING', comment_id, NULL)) VIRTUAL,"
            + " ADD UNIQUE KEY uk_pending_comment (pending_key)";

    @Autowired
    private CommentAiFailLogDao failLogDao;

    /** 本类加过列/键才为 true ⇒ 收尾才删（⛔ 不误删别人已在位的库）。 */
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
        // 判据自证：列与唯一键都真的在位（否则下面测的是一条没有兜底的表）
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

        // 销账后再失败：新 PENDING 必须插得进（旧行已 RESOLVED ⇒ 虚拟列 NULL，不互斥）
        assertThat(failLogDao.insertFailure(COMMENT, PRODUCT, "transport", "reanalyze", "第二轮", 1)).isEqualTo(1);
        assertThat(rows(COMMENT, "PENDING")).isEqualTo(1);
        assertThat(rows(COMMENT, "RESOLVED")).as("旧行保留做审计，⛔ 没被删").isEqualTo(1);

        // 并存的是"一旧一新"：再来一条**同时 PENDING** 仍被挡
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
