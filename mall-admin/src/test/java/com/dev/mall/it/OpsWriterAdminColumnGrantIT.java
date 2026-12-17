package com.dev.mall.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 正式运行账号 {@code ops_writer_admin} 的列级授权探针（台账 F3-R05，连库 IT）。
 *
 * <p>缺口：现有 45 条运维连库 IT 用的是测试账号 {@code mall_it}，不是正式运行账号；列级授权
 * （账号只能写哪些列）这些 IT 证明不了。用 {@code mall_it} 跑通、线上却因缺列权限报 1143 的风险，
 * 只能由本探针闭合。
 *
 * <p>做法：专属 MySQL 容器 → 灌业务表结构 → 用容器内 {@code mysql} CLI 导入
 * {@code document/sql/upgrade-ops-user.sql}（口令运行时随机注入）→ 用 {@code ops_writer_admin}
 * 真正登录，逐条验证：允许的列能写、禁止的列/表报 1143 或 1142、只读列能查、未授权列查不了。
 * 所有写入最后回滚，不落数据。
 */
@Tag("integration")
class OpsWriterAdminColumnGrantIT {

    private static final String PWD_PLACEHOLDER = "'<运行时注入>'";

    /** 与 OpsApprovalChainIT 逐条同序；尾部多一份 `upgrade-comment-ai-fail.sql`，是 ops 用户脚本声明的前置依赖。 */
    private static final List<String> SCHEMA_SCRIPTS = List.of(
            "mall.sql", "upgrade-seckill.sql", "upgrade-comment.sql", "upgrade-payment.sql",
            "upgrade-return-tracking.sql", "upgrade-es-sync-fail.sql", "upgrade-cms-help.sql",
            "upgrade-t54.sql", "upgrade-comment-suspicion.sql",
            "upgrade-t55.sql", "upgrade-t56.sql", "upgrade-t57.sql",
            "upgrade-comment-ai-fail.sql",
            "upgrade-ops-tables.sql");

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mall")
            .withUsername("mall_it")
            .withPassword("mall_it")
            .withUrlParam("allowMultiQueries", "true");

    private static volatile boolean provisioned;
    private static String rootPw;
    private static String writerAdminPwd;

    @Test
    void opsWriterAdminCanWriteAllowedColumnsAndIsDeniedOnForbiddenOnes() throws Exception {
        provision();

        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "ops_writer_admin", writerAdminPwd)) {
            c.setAutoCommit(false);
            try {
                String incidentNo = "INC-GRANT-" + UUID.randomUUID().toString().substring(0, 12);
                long incidentId;
                // 允许：G-41 的列级 INSERT + G-137 的 domain_override（不含 status / fingerprint_active 等生成列）
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO ops_incident (incident_no, fingerprint, type, title, detected_at, source,"
                                + " domain_override) VALUES (?, ?, 'MANUAL_REPORT', 'grant-probe', NOW(), 1, 'C')",
                        Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, incidentNo);
                    ps.setString(2, "grant-probe:" + UUID.randomUUID());
                    ps.executeUpdate();
                    try (ResultSet rs = ps.getGeneratedKeys()) {
                        assertThat(rs.next()).as("允许的列级 INSERT 必须拿到自增 id").isTrue();
                        incidentId = rs.getLong(1);
                    }
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT domain_override FROM ops_incident WHERE incident_no = ?")) {
                    ps.setString(1, incidentNo);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getString(1)).as("G-137 写入的 domain_override 可回读").isEqualTo("C");
                    }
                }

                // 允许：G-85 的列级 INSERT —— 与产品建 run 的 4 列逐列相同
                // （incident_id / trace_id / queue_deadline_at / convergence_deadline_at）
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO ops_diagnosis_run (incident_id, trace_id, queue_deadline_at, convergence_deadline_at)"
                                + " VALUES (?, ?, DATE_ADD(NOW(), INTERVAL 120 SECOND),"
                                + " DATE_ADD(NOW(), INTERVAL 125 SECOND))")) {
                    ps.setLong(1, incidentId);
                    ps.setString(2, "grant-probe-trace");
                    assertThat(ps.executeUpdate()).as("允许的建 run 4 列 INSERT 必须成功").isEqualTo(1);
                }

                // 允许：G-49 表级 INSERT（审计只增不改）
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO ops_audit_event (incident_id, actor, action, before_state, after_state,"
                                + " detail, event_key) VALUES (?, 'grant-probe', 'NOTE', '1', '1', '{}', ?)")) {
                    ps.setLong(1, incidentId);
                    ps.setString(2, "grant-probe:" + UUID.randomUUID());
                    ps.executeUpdate();
                }

                // 允许：G-40 表级 SELECT + G-87 列级 SELECT(id, order_sn)
                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT id FROM ops_incident LIMIT 1")) {
                    assertThat(rs.next()).as("允许的表级 SELECT 必须能执行").isTrue();
                }
                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT id, order_sn FROM oms_order LIMIT 1")) {
                    assertThat(rs.next()).as("允许的列级 SELECT 必须能执行").isTrue();
                }

                // 允许：G-135 只多 owner_admin_id 的 UPDATE；G-136 只可读 ums_admin 的 id/username/nick_name
                long ownerId;
                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT id, username, nick_name FROM ums_admin ORDER BY id LIMIT 1")) {
                    assertThat(rs.next()).as("G-136 列级 SELECT（负责人展示名三列）必须能执行").isTrue();
                    ownerId = rs.getLong(1);
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE ops_incident SET owner_admin_id = ? WHERE incident_no = ?")) {
                    ps.setLong(1, ownerId);
                    ps.setString(2, incidentNo);
                    assertThat(ps.executeUpdate()).as("G-135 列级 UPDATE(owner_admin_id) 必须成功").isEqualTo(1);
                }
                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT owner_admin_id FROM ops_incident WHERE incident_no = '"
                             + incidentNo + "'")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).as("owner_admin_id 已落入该行且可回读").isEqualTo(ownerId);
                }

                // 禁止：G-41 没给 status 列的 INSERT 权限 ⇒ 1143（列级拒绝）
                assertDenied(c, "INSERT INTO ops_incident (incident_no, status) VALUES ('INC-DENIED', 2)",
                        1143, "status 列不在 G-41 的 INSERT 清单里");

                // 禁止：G-42/G-135 只允许 UPDATE(status, resolved_at, owner_admin_id) ⇒ 改 title 报 1143
                assertDenied(c, "UPDATE ops_incident SET title = 'x' WHERE id = -1",
                        1143, "title 列不在 G-42/G-135 的 UPDATE 清单里");

                // 禁止：G-136 只授 ums_admin 的 id/username/nick_name ⇒ password / email 报 1143
                assertDenied(c, "SELECT password FROM ums_admin LIMIT 1",
                        1143, "password 不在 G-136 的 SELECT 清单里");
                assertDenied(c, "SELECT email FROM ums_admin LIMIT 1",
                        1143, "email 不在 G-136 的 SELECT 清单里");

                // 禁止：G-87 只给 oms_order 的 id/order_sn ⇒ 查 pay_amount 报 1143
                assertDenied(c, "SELECT pay_amount FROM oms_order LIMIT 1",
                        1143, "pay_amount 不在 G-87 的 SELECT 清单里");

                // 禁止：ops_writer_admin 对 ops_repair_plan 没有 INSERT（G-45 只有 SELECT）⇒ 1142
                assertDenied(c, "INSERT INTO ops_repair_plan (incident_id, version, action) VALUES (0, 1, 'probe')",
                        1142, "ops_repair_plan 没有 INSERT 授权（计划只能经过程写入）");

                c.rollback();
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    private static void assertDenied(Connection c, String sql, int expectedErrorCode, String scene) {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
            throw new AssertionError(scene + "：语句居然执行成功了（SQL=" + sql + "）");
        } catch (SQLException e) {
            assertThat(e.getErrorCode())
                    .as("%s；期望错误码 %s，实得 %s（%s）", scene, expectedErrorCode, e.getErrorCode(), e.getMessage())
                    .isEqualTo(expectedErrorCode);
        }
    }

    // ------------------------------------------------------------------
    // 容器准备：专属 mall 库 + 业务表结构 + 容器内 mysql CLI 导入 ops 用户脚本
    // ------------------------------------------------------------------

    private static synchronized void provision() {
        if (provisioned) {
            return;
        }
        MYSQL.start();
        try {
            applyBusinessSchema();
            applyUserScriptWithFreshPasswords();
        } catch (SQLException | java.io.IOException e) {
            throw new IllegalStateException("列级授权探针的容器初始化失败（" + e.getClass().getSimpleName() + "）："
                    + e.getMessage(), e);
        }
        provisioned = true;
    }

    private static void applyBusinessSchema() throws SQLException, java.io.IOException {
        try (Connection c = root(); Statement s = c.createStatement()) {
            for (String script : SCHEMA_SCRIPTS) {
                s.execute(readSql(script));
                while (s.getMoreResults() || s.getUpdateCount() != -1) {
                    // 排空多结果集
                }
            }
        }
    }

    /** root 口令按 OpsRepairGatewayIT / OpsApprovalChainIT 的候选依次尝试；两个都不通则直接报错（fail-loud）。 */
    private static Connection root() throws SQLException {
        SQLException last = null;
        for (String pw : List.of("test", "mall_it")) {
            try {
                Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", pw);
                rootPw = pw;
                return c;
            } catch (SQLException e) {
                last = e;
            }
        }
        throw new IllegalStateException("专属容器拿不到 root 连接（两个候选口令都不通）："
                + (last == null ? "?" : last.getMessage()), last);
    }

    /** 把脚本里 4 处 {@code SET @ops_*_pwd} 占位符换成随机口令后，经容器内 mysql CLI 导入。 */
    private static void applyUserScriptWithFreshPasswords() throws SQLException, java.io.IOException {
        String readerPwd = randomSecret();
        String writerPwd = randomSecret();
        writerAdminPwd = randomSecret();
        String definerPwd = randomSecret();
        String injected = readSql("upgrade-ops-user.sql");
        String[][] points = {
                {"@ops_reader_pwd", readerPwd},
                {"@ops_writer_pwd", writerPwd},
                {"@ops_writer_admin_pwd", writerAdminPwd},
                {"@ops_definer_pwd", definerPwd},
        };
        for (String[] pt : points) {
            String pat = "(?m)^SET\\s+" + pt[0] + "\\s*=\\s*'"
                    + Pattern.quote(PWD_PLACEHOLDER.substring(1, PWD_PLACEHOLDER.length() - 1)) + "'";
            assertThat(ItSql.countMatches(Pattern.compile(pat), injected))
                    .as("%s 的 SET 替换点行数", pt[0]).isEqualTo(1);
            injected = injected.replaceFirst(pat,
                    "SET " + pt[0] + " = '" + java.util.regex.Matcher.quoteReplacement(pt[1]) + "'");
        }
        assertThat(rootPw).as("前置：建库步骤已用 root 连上（CLI 投递复用同一条口令）").isNotNull();
        ProcessBuilder pb = new ProcessBuilder("docker", "exec", "-i", "-e", "MYSQL_PWD=" + rootPw,
                MYSQL.getContainerId(), "mysql", "-uroot", "--default-character-set=utf8mb4", "--database=mall");
        Process proc = pb.start();
        try (OutputStream in = proc.getOutputStream()) {
            in.write(injected.getBytes(StandardCharsets.UTF_8));
            in.flush();
        }
        String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc;
        try {
            rc = proc.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("灌脚本的 mysql 客户端被中断：" + e.getMessage(), e);
        }
        assertThat(rc).as("mysql CLI 退出码（stderr=%s）", trim(err, 260)).isEqualTo(0);
        assertThat(err).as("stderr 里不许有 ERROR").doesNotContain("ERROR");
        assertThat(out).as("§4/§5 总结闸没过 ⇒ 判「权限迁移未成功」").doesNotContain("FAIL");
        try (Connection c = root(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong(1)).as("容器内例程总数（10 过程 + 1 函数）").isEqualTo(11);
        }
    }

    private static String readSql(String name) throws java.io.IOException {
        Path dir = null;
        for (Path candidate : List.of(Paths.get("..", "document", "sql"), Paths.get("document", "sql"))) {
            if (Files.isDirectory(candidate)) {
                dir = candidate;
                break;
            }
        }
        if (dir == null) {
            throw new java.io.IOException("找不到 document/sql 目录（surefire 的工作目录是模块目录还是仓库根？）");
        }
        return Files.readString(dir.resolve(name), StandardCharsets.UTF_8);
    }

    private static String randomSecret() {
        return "it-" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String trim(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
