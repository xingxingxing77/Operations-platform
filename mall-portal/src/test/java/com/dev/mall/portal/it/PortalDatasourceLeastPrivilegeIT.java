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
 * MO-WRAP-R2① 收口判据（活体）：portal 运行时最小权限账号 {@code mall_portal}。
 *
 * <p>背景：{@code OpsPortalDatasourceAccountTest} 只钉配置面（账号是不是 root）；本类补该测试头部
 * 「🟡 翻 ✅ 三条件」里的第 2 条（职责外 ops 表零写、零 DDL）与第 3 条的**可写面活体**
 * （业务写路径在非 root 账号下逐条可执行）。第 3 条的「全量 IT 同账号」仍由 portal 全量 IT
 * （本身就跑在非 root 的夹具账号 {@code mall_it} 上）承担；本类不替换它，只补该账号的账户面读数。
 *
 * <p>口径（与 {@code document/sql/upgrade-portal-user.sql} 同源）：
 * <ul>
 *   <li>业务表 + portal 自身确需写的 4 张 ops 表 ⇒ SELECT/INSERT/UPDATE/DELETE；</li>
 *   <li>其余 8 张 ops 表 ⇒ 零授权（连 SELECT 都不给）；</li>
 *   <li>零 DDL / 零 GRANT OPTION。</li>
 * </ul>
 * 变异靶：把 {@link #PORTAL_OPS_RW} 里任一表从授权集移除 ⇒ 正向格恰红；把任一敏感 ops 表放进授权集
 * ⇒ 负向格恰红。
 */
@Tag("integration")
class PortalDatasourceLeastPrivilegeIT {

    /** 夹具库名（{@code MallMysqlContainer} 固定为该值；⛔ 不是运行时 {@code mall}）。 */
    private static final String DB = "mall_it";
    private static final String APP_USER = "mall_portal";
    private static final String APP_PWD = "mall_portal";

    /** portal 运行期确实要写的 ops 表（一手：DAO XML + Java 侧写 SQL 盘点）。 */
    private static final Set<String> PORTAL_OPS_RW = Set.of(
            "ops_audit_event", "ops_fault_injection", "ops_reconcile_receipt", "ops_trade_event");

    /** 其余 ops 表：portal 零授权（连 SELECT 都不给）。 */
    private static final Set<String> PORTAL_OPS_DENIED = Set.of(
            "ops_incident", "ops_incident_evidence", "ops_diagnosis_run", "ops_repair_plan",
            "ops_repair_execution", "ops_diagnosis_event", "ops_workflow_run", "ops_workflow_step");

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
    @DisplayName("生产脚本与活体口径同源：4 张 ops 可写、8 张敏感 ops 不出现、过程 EXECUTE 显式")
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
        // Testcontainers 的 root 口令 = withPassword 那枚（本夹具 = mall_it）；⛔ 不是运行时口令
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
