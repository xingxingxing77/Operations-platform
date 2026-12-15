package com.dev.mall.portal.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.SQLIntegrityConstraintViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 判据（R-P4-3）：{@code oms_order.order_sn} 的唯一索引 {@code uk_order_sn} 在位，重复单号入库被拒。
 *
 * <p>用 {@link MallMysqlContainer} 独立库；索引与 {@code document/sql/upgrade-order-sn-unique.sql} 同一条语句，
 * 若共享夹具里尚未建就现建（与 {@code CommentAiFailLogUniqueIT} 同一做法，不改全局脚本清单）。
 * 夹具行复用 {@code 9999} 段并在 {@code @AfterEach} 删净。
 */
@Tag("integration")
class OrderSnUniqueIT {

    private static final String SN = "202612159999000001";
    private static final String SN2 = "202612159999000002";

    @BeforeAll
    static void ensureSchemaAndIndex() {
        MallMysqlContainer.ensureSchemaLoaded();
        long n = indexCount();
        if (n == 0) {
            MallMysqlContainer.update("ALTER TABLE oms_order ADD UNIQUE KEY uk_order_sn (order_sn)");
        }
        assertThat(indexCount()).as("uk_order_sn 必须在位").isEqualTo(1);
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()"
                        + " AND TABLE_NAME = 'oms_order' AND INDEX_NAME = 'uk_order_sn' AND NON_UNIQUE = 0"))
                .as("必须是唯一索引").isEqualTo(1);
    }

    private static long indexCount() {
        return MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()"
                        + " AND TABLE_NAME = 'oms_order' AND INDEX_NAME = 'uk_order_sn'");
    }

    private static void insert(String sn) {
        MallMysqlContainer.update("INSERT INTO oms_order (member_id, order_sn, receiver_name, receiver_phone)"
                + " VALUES (1, '" + sn + "', 'it', '13900000000')");
    }

    @AfterEach
    void clean() {
        MallMysqlContainer.update("DELETE FROM oms_order WHERE order_sn IN ('" + SN + "', '" + SN2 + "')");
    }

    @Test
    @DisplayName("R-P4-3 判据①：同单号第二次入库被唯一索引拒绝，第一条不受影响")
    void duplicateOrderSnIsRejected() {
        insert(SN);

        assertThatThrownBy(() -> insert(SN))
                .as("重复 order_sn 必须被 uk_order_sn 挡住")
                .isInstanceOf(IllegalStateException.class)
                .hasRootCauseInstanceOf(SQLIntegrityConstraintViolationException.class);

        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM oms_order WHERE order_sn = '" + SN + "'"))
                .as("第一条仍在、未多插").isEqualTo(1);
    }

    @Test
    @DisplayName("R-P4-3 判据②（阳性对照）：不同单号仍能正常入库")
    void differentOrderSnIsAccepted() {
        insert(SN);
        insert(SN2);

        assertThat(MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM oms_order WHERE order_sn IN ('" + SN + "','" + SN2 + "')"))
                .isEqualTo(2);
    }
}
