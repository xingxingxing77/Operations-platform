package com.dev.mall.portal.it;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * portal 运行时最小权限数据库账号 {@code mall_portal} 的活体验证。
 *
 * <p>{@code OpsPortalDatasourceAccountTest} 只验证配置面（数据源账号不是 root）；本类用真实连接补上
 * 运行时行为：职责外的 ops 表零写、零 DDL，且业务写路径在该账号下逐条可执行。全量 IT 本身就跑在
 * 非 root 的夹具账号 {@code mall_it} 上，这一点由 portal 全量 IT 自身承担；本类不替换它，只补充
 * 该账号的授权面验证。
 *
 * <p>权限契约（与 {@code document/sql/upgrade-portal-user.sql} 保持一致）：
 * <ul>
 *   <li>业务表 + portal 确需写的 6 张 ops 表：SELECT/INSERT/UPDATE/DELETE
 *       （L1b/L1d 两表生产脚本只给 SELECT/INSERT；本夹具为简化统一给四件，写入路径只测 INSERT）；</li>
 *   <li>其余 10 张 ops 表：零授权（连 SELECT 都不给）；</li>
 *   <li>零 DDL、零 GRANT OPTION。</li>
 * </ul>
 * 判别力：把 {@link #PORTAL_OPS_RW} 中任一表从授权集移除，正向用例失败；把任一敏感 ops 表加入授权集，
 * 负向用例失败。
 */
@Tag("integration")
class PortalDatasourceLeastPrivilegeIT {

    /** 夹具库名（{@code MallMysqlContainer} 固定为该值；不是运行时使用的 {@code mall} 库）。 */
    private static final String DB = "mall_it";
    private static final String APP_USER = "mall_portal";
    private static final String APP_PWD = "mall_portal";

    /** portal 运行期确实需要写的 ops 表（依据 DAO XML 与 Java 侧写 SQL 的盘点结果）。 */
    private static final Set<String> PORTAL_OPS_RW = Set.of(
            "ops_audit_event", "ops_fault_injection", "ops_reconcile_receipt", "ops_trade_event",
            "ops_trade_fact", "ops_message_attempt");

    /** 其余 ops 表：portal 零授权（连 SELECT 都不给）。 */
    private static final Set<String> PORTAL_OPS_DENIED = Set.of(
            "ops_incident", "ops_incident_evidence", "ops_diagnosis_run", "ops_repair_plan",
            "ops_repair_execution", "ops_diagnosis_event", "ops_workflow_run", "ops_workflow_step",
            "ops_detect_cursor", "ops_observation_snapshot");

    @BeforeAll
    static void provision() throws Exception {
        MallMysqlContainer.ensureSchemaLoaded();
        try (Connection root = rootConnect(); Statement s = root.createStatement()) {
            s.execute("DROP USER IF EXISTS '" + APP_USER + "'@'%'");
            s.execute("CREATE USER '" + APP_USER + "'@'%' IDENTIFIED BY '" + APP_PWD + "'");
            for (String table : tables(s)) {
                boolean allowed = !table.startsWith("ops_") || PORTAL_OPS_RW.contains(table);
                if (allowed) {
                    s.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON `" + DB + "`.`" + table
                            + "` TO '" + APP_USER + "'@'%'");
                }
            }
        }
    }

    @Test
    @DisplayName("业务写路径在该账号下逐条可执行（阳性对照；⛔ 只断「账号不是 root」）")
    void businessWritePathsAreAllowedForTheLeastPrivilegeAccount() throws Exception {
        try (Connection c = appConnect(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            try {
                try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM oms_order")) {
                    assertThat(rs.next()).as("业务表 SELECT 必须可用").isTrue();
                }
                s.executeUpdate("UPDATE oms_order SET status = status WHERE 1 = 0");
                s.executeUpdate("UPDATE pms_sku_stock SET lock_stock = lock_stock WHERE 1 = 0");
                s.executeUpdate("UPDATE sms_coupon_history SET use_status = use_status WHERE 1 = 0");
                s.executeUpdate("INSERT INTO ops_audit_event (actor, action, detail, event_key)"
                        + " VALUES ('it:r2', 'EXECUTE', '{}', 'it:r2:audit')");
                s.executeUpdate("INSERT INTO ops_trade_event (event_type, source, idempotency_key)"
                        + " VALUES ('TRADE_SUCCESS', 'it', 'it:r2:trade')");
                // L1b/L1d：事实与消息尝试的写入路径（生产脚本只给 SELECT/INSERT）
                s.executeUpdate("INSERT INTO ops_trade_fact (fact_key, stage_code, object_type, state,"
                        + " source, source_event_id) VALUES ('it:r2:fact', 'submit', 'order',"
                        + " 'succeeded', 'it', 'it:r2')");
                s.executeUpdate("INSERT INTO ops_message_attempt (attempt_id, event_type, stage, state,"
                        + " occurred_at, source) VALUES ('it:r2:attempt', 'order.cancel.delay',"
                        + " 'delivery_start', 'unknown', NOW(3), 'it')");
            } finally {
                c.rollback();
            }
        }
    }

    @Test
    @DisplayName("职责外 ops 表零写权限（活体 1142）")
    void sensitiveOpsTablesAreDenied() throws Exception {
        try (Connection c = appConnect(); Statement s = c.createStatement()) {
            for (String table : PORTAL_OPS_DENIED) {
                assertThatThrownBy(() -> s.executeUpdate("UPDATE `" + DB + "`.`" + table
                        + "` SET id = id WHERE 1 = 0"))
                        .as("portal 账号对 %s 不应有写权限", table)
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("denied");
            }
        }
    }

    @Test
    @DisplayName("零 DDL / 零 GRANT OPTION（活体 + SHOW GRANTS 反证）")
    void appAccountHasNoDdlAndNoGrantOption() throws Exception {
        try (Connection c = appConnect(); Statement s = c.createStatement()) {
            assertThatThrownBy(() -> s.execute("CREATE TABLE `" + DB + "`.`it_ddl_probe` (id INT)"))
                    .as("portal 账号不应有建表权限")
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("denied");
            assertThatThrownBy(() -> s.execute("GRANT SELECT ON `" + DB + "`.`oms_order`"
                    + " TO 'mall_portal'@'%'"))
                    .as("portal 账号不应有 GRANT 权限")
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("denied");
            StringBuilder grants = new StringBuilder();
            try (ResultSet rs = s.executeQuery("SHOW GRANTS FOR CURRENT_USER()")) {
                while (rs.next()) {
                    grants.append(rs.getString(1)).append('\n');
                }
            }
            assertThat(grants.toString())
                    .as("最小权限账号不得出现 ALL PRIVILEGES / GRANT OPTION：%s", grants)
                    .doesNotContain("ALL PRIVILEGES")
                    .doesNotContain("GRANT OPTION");
        }
    }

    @Test
    @DisplayName("生产脚本与活体口径同源：6 张 ops 可写、10 张敏感 ops 不出现、过程 EXECUTE 显式")
    void productionScriptMatchesTheContract() throws Exception {
        Path sql = findRoot().resolve("document/sql/upgrade-portal-user.sql");
        String text = Files.readString(sql, StandardCharsets.UTF_8);
        assertThat(text).as("脚本必须建的是 mall_portal，⛔ root").contains("'mall_portal'@'%'")
                .doesNotContain("'root'@");
        for (String table : PORTAL_OPS_RW) {
            assertThat(text).as("脚本应含 %s 的 DML 授权", table).contains("`mall`.`" + table + "`");
        }
        for (String table : PORTAL_OPS_DENIED) {
            assertThat(text).as("脚本不应给 %s 任何授权", table).doesNotContain("`mall`.`" + table + "`");
        }
        assertThat(text).contains("GRANT EXECUTE ON PROCEDURE `mall`.`ops_lock_execution_auth`");
        assertThat(text).contains("SET @portal_pwd");
    }

    // ------------------------------------------------------------------

    private static Connection rootConnect() throws SQLException {
        // root 口令取自 MallMysqlContainer 注册容器时设置的密码（本夹具为 mall_it），不是运行时账号的口令
        return DriverManager.getConnection(MallMysqlContainer.jdbcUrl(), "root", MallMysqlContainer.password());
    }

    private static Connection appConnect() throws SQLException {
        return DriverManager.getConnection(MallMysqlContainer.jdbcUrl(), APP_USER, APP_PWD);
    }

    private static List<String> tables(Statement s) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = s.executeQuery(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = '" + DB
                        + "' AND table_type = 'BASE TABLE' ORDER BY table_name")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    private static Path findRoot() {
        Path cur = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && cur != null; i++) {
            if (Files.exists(cur.resolve("document/sql/upgrade-portal-user.sql"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("找不到仓根（往上 6 层都没有 document/sql/upgrade-portal-user.sql）");
    }
}
