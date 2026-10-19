package com.dev.mall.portal.it;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MO-M1c（卡 M1 步骤①的**授权半边**）：三账号的「通道 × 列」负向必须在真 MySQL 上跑出读数。
 *
 * <p>🔴 为什么不用共享夹具：03 §5 那份脚本是 `mall.` 限定的**表级/列级**授权，而 {@link MallMysqlContainer}
 * 的库叫 `mall_it` ⇒ 实测两条跑不动：① 夹具那种「库级 ALL + GRANT OPTION」的账号执行 `CREATE USER` 报 **1227**；
 * ② 对不存在的表做表级 GRANT 报 **1146**（先建空库 `mall` 再授同一张表**仍** 1146）。
 * 这里刻意把守卫容器起成库名 `mall`（业务表也在里面，授权目标才真实存在），并用 **root** 连接灌账号脚本
 * —— root 候选口令的形制抄 mall-admin 的 {@code AiQueryGateAuditIT}，独立容器的形制抄同包的
 * {@code UnmigratedSchemaGuardIT}。⛔ 这条通道一旦不通就要改主链夹具，别在测试里退回"拿主账号当 ops 账号"。
 *
 * <p>🔴 口令：本类**自己随机生成**、只在进程内用，⛔ 不进文件、⛔ 不进断言消息、⛔ 不进日志。
 * 占位符替换带判据（替换次数必须 = 4 且脚本里不残留占位符），否则报"脚本没被完整注入"，
 * 免得替换这步本身变成假绿的来源。
 *
 * <p>过程调用族与逐过程事务边界（03 §5.2-4/5）另批（本类只覆盖有效权限与通道负向）。
 */
@Tag("integration")
@DisplayName("MO-M1c ops 三账号授权负向：库名 mall 的专属守卫容器 + root 灌脚本")
class OpsAccountGuardIT {

    private static final String USER_SCRIPT = "upgrade-ops-user.sql";
    private static final String PWD_PLACEHOLDER = "'<运行时注入>'";

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mall")
            .withUsername("mall_it")
            .withPassword("mall_it")
            .withUrlParam("allowMultiQueries", "true");

    /** 种子计数器：保证每条用例造的 plan/incident 互不撞唯一键。 */
    private static final java.util.concurrent.atomic.AtomicInteger SEED_SEQ = new java.util.concurrent.atomic.AtomicInteger(1000);

    /** 灌完之后由本进程持有的三枚运行账号口令（⛔ 打印）。 */
    private static String readerPwd;
    private static String writerPwd;
    private static String writerAdminPwd;

    /** §4/§5 由 mysql CLI 打出来的回显（账本计数与后置校验读数），断言"脚本真跑到那两段"。 */
    private static String ledgerEcho;

    private static boolean provisioned;

    @BeforeAll
    static synchronized void provision() {
        if (provisioned) {
            return;
        }
        MYSQL.start();
        try {
            applyBusinessSchema();
            applyUserScriptWithFreshPasswords();
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("ops 守卫容器初始化失败（" + e.getClass().getSimpleName() + "）："
                    + e.getMessage(), e);
        }
        provisioned = true;
    }

    @AfterAll
    static void wipePasswords() {
        readerPwd = null;
        writerPwd = null;
        writerAdminPwd = null;
    }

    /** 业务表 + ops 十表（M9-fixtures 起）：授权目标表必须真实存在，否则脚本会撞 1146（那是夹具缺件，不是产品病）。 */
    private static void applyBusinessSchema() throws SQLException, IOException {
        List<String> scripts = new ArrayList<>(MallMysqlContainer.SCHEMA_SCRIPTS);
        // pms_es_sync_fail_log 只出现在 admin 那份清单里，而 03 §5 给了 ops_reader SELECT ⇒ 本容器也得灌它
        if (!scripts.contains("upgrade-es-sync-fail.sql")) {
            scripts.add("upgrade-es-sync-fail.sql");
        }
        try (Connection c = root(); Statement s = c.createStatement()) {
            for (String script : scripts) {
                s.execute(MallMysqlContainer.readSql(script));
                while (s.getMoreResults() || s.getUpdateCount() != -1) {
                    // 排空多结果集（与共享夹具同一条处理）
                }
            }
        }
    }

    /** Testcontainers 容器的 root 口令（下面 CLI 投递要用同一条，⛔ 两处各猜一套）。 */
    private static String rootPw;

    /** root 候选口令（Testcontainers 的 MySQL 镜像 root 口令取值随版本不同，照 AiQueryGateAuditIT 试两条）。 */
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
        throw new IllegalStateException("守卫容器拿不到 root 连接（两个候选口令都不通）："
                + (last == null ? "?" : last.getMessage()), last);
    }

    private static void applyUserScriptWithFreshPasswords() throws SQLException, IOException {
        readerPwd = randomSecret();
        writerPwd = randomSecret();
        writerAdminPwd = randomSecret();
        String definerPwd = randomSecret();
        String script = MallMysqlContainer.readSql(USER_SCRIPT);

        // 🔴 替换判据按**变量名**逐条钉，⛔ 数占位符总个数：本脚本里 '<运行时注入>' 字面共 9 处
        //    （4 处是 SET 替换点、4 处是 §0 前置断言里"还替没替"的比较右值、1 处注释），
        //    只有 4 处 SET 行该被换掉，§0 那四处必须原样留着（它就是靠比对占位符判"未替换"）。
        String injected = script;
        String[][] points = {
                {"@ops_reader_pwd", readerPwd},
                {"@ops_writer_pwd", writerPwd},
                {"@ops_writer_admin_pwd", writerAdminPwd},
                {"@ops_definer_pwd", definerPwd},
        };
        for (String[] pt : points) {
            String pat = "(?m)^SET\s+" + pt[0] + "\s*=\s*'" + java.util.regex.Pattern.quote(PWD_PLACEHOLDER.substring(1, PWD_PLACEHOLDER.length() - 1)) + "'";
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(pat).matcher(injected);
            int hits = 0;
            while (m.find()) {
                hits++;
            }
            assertThat(hits).as("%s 的替换点行数", pt[0]).isEqualTo(1);
            injected = injected.replaceFirst(pat, "SET " + pt[0] + " = '" + java.util.regex.Matcher.quoteReplacement(pt[1]) + "'");
        }
        // ⛔ 拿固定空格数做字面比对（那条一旦源文件改对齐就恒真）⇒ 这里用同一个形状的正则再扫一遍全量
        java.util.regex.Pattern leftover = java.util.regex.Pattern.compile(
                "(?m)^SET\\s+@ops_\\w+_pwd\\s*=\\s*" + java.util.regex.Pattern.quote(PWD_PLACEHOLDER));
        assertThat(leftover.matcher(injected).find())
                .as("四处 SET 替换点都换完后，不该再有未替换的 SET 行").isFalse();

        // 🔴 投递通道 = 容器里的真 `mysql` CLI（脚本里有 `DELIMITER $$`，那是**客户端**指令、不是服务端 SQL，
        //    走 JDBC 整份灌必炸：实测 `... right syntax to use near 'DELIMITER $$ CREATE PROCEDURE ...'`）。
        //    这条通道与 M1d 在真库上执行用的那条同形（`docker exec -i … mysql < 脚本`），⛔ 在测试里自写拆句器
        //    ——拆句器写错就是"脚本没被执行完"却读成绿灯。非交互 CLI 遇错即中止 ⇒ 退出码与 stderr 就是判据。
        // 口令走 MYSQL_PWD 环境变量（⛔ 进 argv——那会落在进程命令行里），且必须先拿到过 root 连接才有值
        assertThat(rootPw).as("前置：§0 之前的建库步骤已用 root 连上（CLI 投递复用同一条口令）").isNotNull();
        ProcessBuilder pb = new ProcessBuilder("docker", "exec", "-i", "-e", "MYSQL_PWD=" + rootPw,
                MYSQL.getContainerId(), "mysql", "-uroot", "--default-character-set=utf8mb4", "--database=mall");
        pb.redirectErrorStream(false);
        Process proc = pb.start();
        try (java.io.OutputStream in = proc.getOutputStream()) {
            in.write(injected.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            in.flush();
        }
        String out = new String(proc.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        String err = new String(proc.getErrorStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        int rc;
        try {
            rc = proc.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("灌脚本的 mysql 客户端被中断：" + e.getMessage(), e);
        }
        assertThat(rc).as("mysql CLI 退出码（stderr=%s）", err.substring(0, Math.min(err.length(), 260))).isEqualTo(0);
        assertThat(err).as("stderr 里不许有 ERROR").doesNotContain("ERROR");
        // 脚本自带 10 个 PASS 闸（§4 账本三态与顺序 + §5 的 §5.2 后置校验族）⇒ 拿它自己的闸当判据：
        //    数到的 PASS 必须 = 10 且零 FAIL，否则等于"脚本跑完了但没人核对权限是否真生效"。
        // ⛔ 数 PASS 的条数——那随数据变（每行一个 verdict），恒真且一改脚本就漂；改钉**闸名字符串**：
        //    这四条是 §4/§5 的总结闸，任何一条没过，脚本自己的输出里就会出现对应的 FAIL 文案。
        assertThat(out).as("§4/§5 任一总结闸没过 ⇒ 判「权限迁移未成功」").doesNotContain("FAIL");
        assertThat(out).as("§4 账本执行闸").contains("PASS 可以继续 §5");
        assertThat(out).as("§4 先撤后授顺序闸").contains("PASS 先撤后授");
        assertThat(out).as("§5 被撤列↔写入入口对照表全过").contains("PASS 对照表全过");
        assertThat(out).as("§5 角色激活口径").contains("PASS 登录不激活任何角色");
        ledgerEcho = out;
    }

    private static String randomSecret() {
        byte[] buf = new byte[24];
        new java.security.SecureRandom().nextBytes(buf);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    private static Connection as(String user, String password) throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), user, password);
    }

    /**
     * 权限拒绝的判据：错误码按**通道**分——表级不给 ⇒ 1142；列级不给 ⇒ 1143（`denied ... for column 'x'`，本批实测）。
     * ⛔ 通篇钉 1142（卡 M1 步骤① 那个口径在列级通道上不成立）；真正有牙的是消息点名的对象，故 mustMention 必填。
     */
    private static void assertDenied(String err, String mustMention) {
        assertThat(err).as("被拒且消息点名 %s", mustMention)
                .isNotNull()
                .matches("(1142|1143):.*")
                .contains(mustMention);
    }

    /** 以某个 ops 账号跑一条 SQL，返回报错文本；跑通返回 null（⛔ 拿"没报错"当"权限对"，调用方要配阳性对照）。 */
    private static String errorOf(String user, String password, String sql) {
        try (Connection c = as(user, password); Statement s = c.createStatement()) {
            s.execute(sql);
            return null;
        } catch (SQLException e) {
            return e.getErrorCode() + ":" + e.getMessage();
        }
    }

    private static String columnPrivileges(String grantee, String table) {
        try (Connection c = root(); PreparedStatement ps = c.prepareStatement(
                "SELECT PRIVILEGE_TYPE FROM information_schema.COLUMN_PRIVILEGES"
                        + " WHERE GRANTEE = ? AND TABLE_SCHEMA = 'mall' AND TABLE_NAME = ?")) {
            ps.setString(1, "'" + grantee + "'@'%'");
            ps.setString(2, table);
            List<String> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
            return String.join(",", out);
        } catch (SQLException e) {
            throw new IllegalStateException("COLUMN_PRIVILEGES 回读失败：" + e.getMessage(), e);
        }
    }

    /** 列级授权面逐列回读（`列:权限` 逗号串），用于「恰好两列」这类集合断言。 */
    private static String columnPrivilegeMap(String grantee, String table) {
        try (Connection c = root(); PreparedStatement ps = c.prepareStatement(
                "SELECT CONCAT(COLUMN_NAME, ':', PRIVILEGE_TYPE) FROM information_schema.COLUMN_PRIVILEGES"
                        + " WHERE GRANTEE = ? AND TABLE_SCHEMA = 'mall' AND TABLE_NAME = ? ORDER BY COLUMN_NAME")) {
            ps.setString(1, "'" + grantee + "'@'%'");
            ps.setString(2, table);
            List<String> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
            return String.join(",", out);
        } catch (SQLException e) {
            throw new IllegalStateException("COLUMN_PRIVILEGES 回读失败：" + e.getMessage(), e);
        }
    }

    /** 表级授权行数（列级授权不落这张视图 ⇒ 用它证「没有表级兜底」）。 */
    private static long tablePrivilegeCount(String grantee, String table) {
        try (Connection c = root(); PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.TABLE_PRIVILEGES"
                        + " WHERE GRANTEE = ? AND TABLE_SCHEMA = 'mall' AND TABLE_NAME = ?")) {
            ps.setString(1, "'" + grantee + "'@'%'");
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("TABLE_PRIVILEGES 回读失败：" + e.getMessage(), e);
        }
    }

    private static long planRows() {
        try (Connection c = root(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM mall.ops_repair_plan")) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException("回读失败：" + e.getMessage(), e);
        }
    }

    /** 建一行合法的计划草案（`ops_writer` 的获准列，⛔ 带 status/审批列），给后面的负向当底。 */
    private static long seedPlanViaWriter() {
        try (Connection c = as("ops_writer", writerPwd); Statement s = c.createStatement()) {
            // ⛔ 写死 (incident_id=1,version=1)：本类的用例不止一次建草案，第二发就撞 uk_ops_plan_version
            //    （那是"计划同案同版唯一"在替我们守规矩，不是夹具病 ⇒ 用计数器把每次的种子分开）
            int seq = SEED_SEQ.incrementAndGet();
            s.executeUpdate("INSERT INTO mall.ops_repair_plan(incident_id,version,action,preconditions,risk_level,reason,created_by)"
                    + " VALUES (" + seq + ",1,'reconcile_order_payment','{}',2,'seed','agent')", Statement.RETURN_GENERATED_KEYS);
            try (ResultSet rs = s.getGeneratedKeys()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("ops_writer 建草案失败（列级 INSERT 清单漂了？）：" + e.getMessage(), e);
        }
    }

    private static long seedIncidentViaWriter() {
        try (Connection c = as("ops_writer", writerPwd); Statement s = c.createStatement()) {
            int seq = SEED_SEQ.incrementAndGet();
            s.executeUpdate("INSERT INTO mall.ops_incident(incident_no,fingerprint,type,title,detected_at)"
                    + " VALUES('INC-20261015-S" + seq + "','fp-seed-" + seq + "','PAY_ORDER_MISMATCH','t',NOW())", Statement.RETURN_GENERATED_KEYS);
            try (ResultSet rs = s.getGeneratedKeys()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("ops_writer 建事件失败：" + e.getMessage(), e);
        }
    }

    @Test
    void objectsAndAccountsMatchTheLedgerAfterScript() {
        provision();
        assertThat(count("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='mall' AND TABLE_NAME LIKE 'ops\\_%'"))
                .as("十二表（MO-M12wf 起：ops 九表 + ops_trade_event + 工作流两表）").isEqualTo(12);
        assertThat(one("SELECT GROUP_CONCAT(ROUTINE_NAME ORDER BY ROUTINE_NAME)"
                + " FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall'"
                + " AND ROUTINE_NAME IN ('ops_lock_execution_auth','ops_approve_plan','ops_plan_transition',"
                + "'ops_event_append','ops_budget_apply','ops_request_cancel','ops_run_lifecycle','ops_compute_command_digest')"))
                .as("7 过程 + 1 函数，一枚不多一枚不少")
                .isEqualTo("ops_approve_plan,ops_budget_apply,ops_compute_command_digest,ops_event_append,"
                        + "ops_lock_execution_auth,ops_plan_transition,ops_request_cancel,ops_run_lifecycle");
        assertThat(one("SELECT GROUP_CONCAT(DISTINCT ROUTINE_TYPE) FROM information_schema.ROUTINES"
                + " WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_NAME LIKE 'ops\\_%'"))
                .as("过程与函数的类型别写反").isEqualTo("FUNCTION,PROCEDURE");
        assertThat(one("SELECT GROUP_CONCAT(DISTINCT DEFINER) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall'"
                + " AND ROUTINE_NAME IN ('ops_approve_plan','ops_plan_transition','ops_lock_execution_auth',"
                + "'ops_event_append','ops_budget_apply','ops_request_cancel','ops_run_lifecycle','ops_compute_command_digest')"))
                .as("七枚对象定义者同一").isEqualTo("ops_definer@%");
        assertThat(count("SELECT COUNT(*) FROM mysql.user WHERE user IN ('ops_reader','ops_writer','ops_writer_admin','ops_definer')"))
                .isEqualTo(4);
        assertThat(one("SELECT account_locked FROM mysql.user WHERE user='ops_definer'")).as("定义者账户登录后不可用").isEqualTo("Y");
    }

    @Test
    void readerIsReadOnlyOutsideWhitelist() {
        provision();
        assertThat(errorOf("ops_reader", readerPwd, "SELECT COUNT(*) FROM mall.oms_order")).isNull();
        assertThat(errorOf("ops_reader", readerPwd, "SELECT COUNT(*) FROM mall.ops_incident")).isNull();
        // 🔴 MO-M2d（2026-10-19 用户拍板推翻 §5-Q4(乙)）：三表 SELECT 已扩（G-98/G-99/G-100，D92 第十四轮）
        //    ⇒ 原负向例 ums_member 翻成**阳性对照**（有授权必须真读得通，⛔ 不拿"没报错"当"权限对"）；
        //    负向例换仍在外面那张业务表 pms_product。
        assertThat(errorOf("ops_reader", readerPwd, "SELECT COUNT(*) FROM mall.sms_coupon_history"))
                .as("MO-M2d 扩授权阳性对照（G-98）").isNull();
        assertThat(errorOf("ops_reader", readerPwd, "SELECT COUNT(*) FROM mall.ums_member"))
                .as("MO-M2d 扩授权阳性对照（G-99）").isNull();
        assertThat(errorOf("ops_reader", readerPwd, "SELECT COUNT(*) FROM mall.ums_integration_change_history"))
                .as("MO-M2d 扩授权阳性对照（G-100）").isNull();
        assertThat(errorOf("ops_reader", readerPwd, "SELECT COUNT(*) FROM mall.pms_product"))
                .as("白名单外的业务表（原 ums_member 例随扩授权翻阳，负向换 pms_product）")
                .matches("(1142|1143):.*");
        assertThat(errorOf("ops_reader", readerPwd, "UPDATE mall.ops_incident SET title='x' WHERE id=1"))
                .matches("(1142|1143):.*");
    }

    @Test
    void writerAdminReadsTheReportOrderFace() {
        provision();
        long orderId = seedReportOrder();
        try {
            // 阳性对照：人工报障口的真实读面 `SELECT id ... WHERE order_sn=?`（OpsIncidentController:269）
            assertThat(errorOf("ops_writer_admin", writerAdminPwd,
                    "SELECT id FROM mall.oms_order WHERE order_sn = '" + REPORT_ORDER_SN + "' ORDER BY id LIMIT 1"))
                    .as("报障口读面（id + WHERE order_sn）").isNull();
            // 授权面自证：id/order_sn 两列都真的授了（精确集合由 D92 现库两栏验证钉住）
            assertThat(columnPrivilegeMap("ops_writer_admin", "oms_order"))
                    .as("列级授权面").contains("id:SELECT", "order_sn:SELECT");
        } finally {
            deleteReportOrder(orderId);
        }
    }

    @Test
    void writerAdminCannotReadOtherOrderColumns() {
        provision();
        long orderId = seedReportOrder();
        try {
            // 反向：同一张表的未授权列仍被拒（证明是列级授权，不是顺手放开了整表）
            assertDenied(errorOf("ops_writer_admin", writerAdminPwd,
                    "SELECT member_username FROM mall.oms_order WHERE id = " + orderId),
                    "for column 'member_username'");
            // 写通道仍关（R-41 的表级 REVOKE 不与本授权相干）
            assertDenied(errorOf("ops_writer_admin", writerAdminPwd,
                    "UPDATE mall.oms_order SET status = status WHERE id = " + orderId),
                    "for table 'oms_order'");
            assertThat(tablePrivilegeCount("ops_writer_admin", "oms_order"))
                    .as("表级 SELECT 兜底").isZero();
            assertThat(columnPrivilegeMap("ops_writer_admin", "oms_order"))
                    .as("未授权列不在授权面").doesNotContain("member_username");
        } finally {
            deleteReportOrder(orderId);
        }
    }

    private static final String REPORT_ORDER_SN = "D104PRIV-ORDER-1";
    private static final long REPORT_ORDER_ID = 9700001L;

    private static long seedReportOrder() {
        try (Connection c = root(); Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM mall.oms_order WHERE id = " + REPORT_ORDER_ID);
            s.executeUpdate("INSERT INTO mall.oms_order (id, member_id, order_sn, create_time, status, pay_type,"
                    + " order_type, source_type, total_amount, pay_amount, confirm_status, delete_status,"
                    + " receiver_name, receiver_phone)"
                    + " VALUES (" + REPORT_ORDER_ID + ", 1, '" + REPORT_ORDER_SN + "', NOW(), 0, 0, 0, 1, 1.00, 1.00, 0, 0,"
                    + " 'IT d104priv', '19900099600')");
            return REPORT_ORDER_ID;
        } catch (SQLException e) {
            throw new IllegalStateException("造单失败：" + e.getMessage(), e);
        }
    }

    private static void deleteReportOrder(long orderId) {
        try (Connection c = root(); Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM mall.oms_order WHERE id = " + orderId);
        } catch (SQLException ignored) {
            // 收尾不掩盖判据失败
        }
    }

    @Test
    void approvalColumnsAndEligibilityAreClosedOnBothChannels() {
        provision();
        long id = seedPlanViaWriter();
        long before = planRows();

        // UPDATE 通道：三条状态旁路 SQL 用真账号直跑（⛔ 只调 HTTP 期待 409 不算证明）
        assertThat(errorOf("ops_writer_admin", writerAdminPwd,
                "UPDATE mall.ops_repair_plan SET status=3 WHERE id=" + id + " AND status=11")).matches("(1142|1143):.*");
        assertThat(errorOf("ops_writer_admin", writerAdminPwd,
                "UPDATE mall.ops_repair_plan SET status=4 WHERE id=" + id + " AND status IN (10,11)")).matches("(1142|1143):.*");
        assertThat(errorOf("ops_writer_admin", writerAdminPwd,
                "UPDATE mall.ops_repair_plan SET approved_by='fake', approved_at=NOW() WHERE id=" + id)).matches("(1142|1143):.*");
        assertThat(errorOf("ops_writer", writerPwd,
                "UPDATE mall.ops_repair_plan SET approved_command_digest=REPEAT('a',64) WHERE id=" + id)).matches("(1142|1143):.*");

        // INSERT 通道：整行带审批四列+资格位 / 只插摘要列 / 只插审批人 三变体，都要拒且回读无新行
        List<String> inserts = List.of(
                "INSERT INTO mall.ops_repair_plan(incident_id,version,action,preconditions,risk_level,reason,created_by,status,approved_by,approved_at,approved_command_digest,approval_eligible)"
                        + " VALUES(99,9,'reconcile_order_payment','{}',2,'fake','agent',4,'fake',NOW(),REPEAT('b',64),1)",
                "INSERT INTO mall.ops_repair_plan(incident_id,version,action,preconditions,risk_level,reason,created_by,approved_command_digest)"
                        + " VALUES(98,1,'reconcile_order_payment','{}',2,'fake','agent',REPEAT('c',64))",
                "INSERT INTO mall.ops_repair_plan(incident_id,version,action,preconditions,risk_level,reason,created_by,approved_by)"
                        + " VALUES(97,1,'reconcile_order_payment','{}',2,'fake','agent','fake')");
        for (String sql : inserts) {
            assertThat(errorOf("ops_writer", writerPwd, sql)).as(sql.substring(0, 40)).matches("(1142|1143):.*");
            assertThat(errorOf("ops_writer_admin", writerAdminPwd, sql)).matches("(1142|1143):.*");
        }
        // 只多带 status、其余列全部获准（⛔ 拿"整行还带着未授权摘要列"那条蒙对，它证的是摘要列不是 status）
        assertThat(errorOf("ops_writer", writerPwd,
                "INSERT INTO mall.ops_repair_plan(incident_id,version,action,preconditions,risk_level,reason,created_by,status)"
                        + " VALUES(96,1,'reconcile_order_payment','{}',2,'fake','agent',4)")).matches("(1142|1143):.*");
// 🔴 列级通道的牙：消息必须点到那一列（本批实测 plan/run/event/execution 的列级拒绝都报 1143
        //    `denied ... for column 'x'`，而表级拒绝报 1142 ⇒ 卡 M1 步骤① 通篇写 1142 是错的口径）
        assertDenied(errorOf("ops_writer", writerPwd,
                "INSERT INTO mall.ops_repair_plan(incident_id,version,action,preconditions,risk_level,reason,created_by,status)"
                        + " VALUES(95,1,'reconcile_order_payment','{}',2,'fake','agent',4)"), "for column 'status'");
        assertDenied(errorOf("ops_writer", writerPwd,
                "UPDATE mall.ops_diagnosis_run SET budget_limit=7777.0000 WHERE id=1"), "for column 'budget_limit'");
        // 这一条报 1142 而非 1143：`ops_writer_admin` 对 plan **既无表级也无列级** UPDATE ⇒ 服务器在表级就拒了，
        //    压根走不到列检查。⇒「码点哪一级」本身就是通道的读数（1143 只在账号对该表持有别的列级授权时才出现）
        assertDenied(errorOf("ops_writer_admin", writerAdminPwd,
                "UPDATE mall.ops_repair_plan SET approval_eligible=1 WHERE id=1"), "for table 'ops_repair_plan'");
        assertThat(planRows()).as("三条 INSERT 通道全拒后库里没多行").isEqualTo(before);

        // 授权面自证：admin 对 plan 零列级行；writer 的可插列集合不含审批四列与资格位与 status
        assertThat(columnPrivileges("ops_writer_admin", "ops_repair_plan")).as("admin 对 plan 无任何列级授权").isEmpty();
        String writerCols = columnPrivileges("ops_writer", "ops_repair_plan");
        for (String banned : List.of("approved_by", "approved_at", "approved_command_digest", "approval_eligible", "status")) {
            assertThat(writerCols).as("ops_writer 对 plan 的可插列集合不含 " + banned).doesNotContain(banned.toUpperCase());
        }
    }

    @Test
    void appendOnlyTablesAreSelectPlusInsertOnly() {
        provision();
        long incidentId = seedIncidentViaWriter();
        // 阳性对照：INSERT 插得进（不然"UPDATE 被拒"是恒真）
        assertThat(errorOf("ops_writer", writerPwd,
                "INSERT INTO mall.ops_incident_evidence(incident_id,source_type,reference_id,payload,observed_at) VALUES("
                        + incidentId + ",1,'oms_order:1','{}',NOW())")).isNull();
        assertThat(errorOf("ops_writer", writerPwd,
                "INSERT INTO mall.ops_audit_event(actor,action,event_key) VALUES('svc:gateway','CREATE','sec:r1:CREATE')")).isNull();

        for (String table : List.of("ops_incident_evidence", "ops_audit_event", "ops_diagnosis_event")) {
            assertThat(errorOf("ops_writer", writerPwd, "UPDATE mall." + table + " SET " + updateClause(table) + " WHERE id=1"))
                    .as("ops_writer 对 " + table + " 的 UPDATE").matches("(1142|1143):.*");
            assertThat(errorOf("ops_writer", writerPwd, "DELETE FROM mall." + table + " WHERE id=1"))
                    .as("ops_writer 对 " + table + " 的 DELETE").matches("(1142|1143):.*");
            assertThat(errorOf("ops_writer_admin", writerAdminPwd, "UPDATE mall." + table + " SET " + updateClause(table) + " WHERE id=1"))
                    .as("ops_writer_admin 对 " + table + " 的 UPDATE").matches("(1142|1143):.*");
            assertThat(errorOf("ops_writer_admin", writerAdminPwd, "DELETE FROM mall." + table + " WHERE id=1"))
                    .as("ops_writer_admin 对 " + table + " 的 DELETE").matches("(1142|1143):.*");
        }
    }

    private static String updateClause(String table) {
        switch (table) {
            case "ops_incident_evidence":
                return "reference_id='x'";
            case "ops_diagnosis_event":
                return "event_type='x'";
            default:
                return "action='NOTE'";
        }
    }

    @Test
    void runBudgetAndLifecycleColumnsAreNotWritable() {
        provision();
        try (Connection c = as("ops_writer", writerPwd); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO mall.ops_diagnosis_run(incident_id) VALUES (1)");
        } catch (SQLException e) {
            throw new IllegalStateException("ops_writer 建 run 失败（列级 INSERT 清单漂了？）：" + e.getMessage(), e);
        }
        long runId = oneLong("SELECT id FROM mall.ops_diagnosis_run ORDER BY id DESC LIMIT 1");

        // 阳性对照：获准列改得动
        assertThat(errorOf("ops_writer", writerPwd,
                "UPDATE mall.ops_diagnosis_run SET diagnosis='{\"x\":1}' WHERE id=" + runId)).isNull();

        // 预算四列 / 序号水位 / 生命周期列：UPDATE 与 INSERT 两条通道都点名单列测
        for (String col : List.of("budget_limit = 9999.0000", "budget_reserved = 5", "budget_settled = 5",
                "budget_overrun = 1", "last_event_seq = 99", "worker_owner = 'x'", "lease_until = NOW()",
                "heartbeat_at = NOW()", "fence = 9", "status = 3", "finished_at = NOW()")) {
            assertThat(errorOf("ops_writer", writerPwd,
                    "UPDATE mall.ops_diagnosis_run SET " + col + " WHERE id=" + runId))
                    .as("run 的 " + col.split(" ")[0] + " 不许由普通账号直改").matches("(1142|1143):.*");
        }
        for (String col : List.of("budget_limit", "budget_reserved", "budget_settled", "budget_overrun",
                "last_event_seq", "worker_owner", "lease_until", "heartbeat_at", "fence", "status", "finished_at")) {
            assertThat(columnPrivileges("ops_writer", "ops_diagnosis_run"))
                    .as("run 的 " + col + " 不在列级清单").doesNotContain(col.toUpperCase());
        }
        // 建 run 时显式带预算初值 ⇒ 三条全拒，回读证明新行只有 DDL 默认值
        assertThat(errorOf("ops_writer", writerPwd,
                "INSERT INTO mall.ops_diagnosis_run(incident_id,budget_limit,budget_reserved,last_event_seq) VALUES(2,9999.0000,5,99)"))
                .matches("(1142|1143):.*");
        assertThat(one("SELECT CONCAT(budget_limit,'|',budget_reserved,'|',last_event_seq,'|',status,'|',fence) FROM mall.ops_diagnosis_run WHERE id=" + runId))
                .as("新行只能取 DDL 默认值").isEqualTo("2.0000|0.0000|0|1|0");

        // 🔴 混改允许+禁止列 ⇒ 整句拒绝且无任何部分写入（这条是"权限累加"最容易漏的形状）
        assertThat(errorOf("ops_writer", writerPwd,
                "UPDATE mall.ops_diagnosis_run SET diagnosis='{\"y\":2}', budget_limit=8888.0000 WHERE id=" + runId))
                .matches("(1142|1143):.*");
        assertThat(one("SELECT CONCAT(JSON_UNQUOTE(JSON_EXTRACT(diagnosis, '$.x')), '|', budget_limit) FROM mall.ops_diagnosis_run WHERE id=" + runId))
                .as("整句拒 ⇒ diagnosis 也停在改前的值").isEqualTo("1|2.0000");
    }

    @Test
    void accountingColumnsAndExecutionInitialStateCannotBeForged() {
        provision();
        assertThat(errorOf("ops_writer", writerPwd, "INSERT INTO mall.ops_diagnosis_run(incident_id) VALUES (77)")).isNull();
        long runId = oneLong("SELECT MAX(id) FROM mall.ops_diagnosis_run");
        // 阳性对照：普通事件（class 走默认、账务列全空）插得进
        assertThat(errorOf("ops_writer", writerPwd,
                "INSERT INTO mall.ops_diagnosis_event(run_id,seq,event_type,payload) VALUES(" + runId + ",1,'run_queued','{}')")).isNull();
        assertThat(errorOf("ops_writer", writerPwd,
                "INSERT INTO mall.ops_diagnosis_event(run_id,seq,event_type,payload,event_class) VALUES(" + runId + ",2,'x','{}',2)"))
                .as("event_class 不在列级 INSERT 清单").matches("(1142|1143):.*");
        assertThat(errorOf("ops_writer", writerPwd,
                "INSERT INTO mall.ops_diagnosis_event(run_id,seq,event_type,payload,reservation_id) VALUES(" + runId + ",3,'x','{}','R1')"))
                .matches("(1142|1143):.*");
        for (String col : List.of("event_class", "reservation_id", "budget_event_kind", "price_table_version", "fx_rate_version")) {
            assertThat(columnPrivileges("ops_writer", "ops_diagnosis_event"))
                    .as("账务列 " + col + " 不在清单").doesNotContain(col.toUpperCase());
        }

        // execution：插不出"一创建就 VERIFIED"，fence 也给不了值
        long planId = seedPlanViaWriter();
        String ok = errorOf("ops_writer_admin", writerAdminPwd,
                "INSERT INTO mall.ops_repair_execution(plan_id,plan_version,order_id,action,params_digest,params_snapshot,preconditions_snapshot,idempotency_key,precheck_result)"
                        + " VALUES(" + planId + ",1,1,'reconcile_order_payment',REPEAT('d',64),'{}','{}','" + planId + ":reconcile_order_payment:1','{}')");
        assertThat(ok).as("阳性对照：不带 status/fence 的执行记录插得进").isNull();
        assertThat(errorOf("ops_writer_admin", writerAdminPwd,
                "INSERT INTO mall.ops_repair_execution(plan_id,plan_version,order_id,action,params_digest,params_snapshot,preconditions_snapshot,idempotency_key,precheck_result,status)"
                        + " VALUES(" + planId + ",2,1,'reconcile_order_payment',REPEAT('d',64),'{}','{}','" + planId + ":reconcile_order_payment:2','{}',4)"))
                .as("带 status=4 的执行记录插不进").matches("(1142|1143):.*");
        assertThat(errorOf("ops_writer_admin", writerAdminPwd,
                "INSERT INTO mall.ops_repair_execution(plan_id,plan_version,order_id,action,params_digest,params_snapshot,preconditions_snapshot,idempotency_key,precheck_result,fence)"
                        + " VALUES(" + planId + ",3,1,'reconcile_order_payment',REPEAT('d',64),'{}','{}','" + planId + ":reconcile_order_payment:3','{}',7)"))
                .as("带 fence=7 的执行记录插不进").matches("(1142|1143):.*");
        assertThat(oneLong("SELECT COUNT(*) FROM mall.ops_repair_execution WHERE status<>4"))
                .as("只有那条合法行在库里").isEqualTo(1);
    }

    @Test
    void tableLevelRevokeDoesNotClearColumnGrants() {
        provision();
        // 前提：账本落完之后 admin 对 plan 是零列级行
        assertThat(columnPrivileges("ops_writer_admin", "ops_repair_plan")).as("起点：零列级").isEmpty();
        try (Connection c = root(); Statement s = c.createStatement()) {
            long trapPlan = seedPlanViaWriter();
            s.executeUpdate("GRANT UPDATE (status) ON mall.ops_repair_plan TO 'ops_writer_admin'@'%'");
            assertThat(errorOf("ops_writer_admin", writerAdminPwd,
                    "UPDATE mall.ops_repair_plan SET status=2 WHERE id=" + trapPlan))
                    .as("前置阳性对照：列级授权确实生效（否则下面「撤掉了」全是空匹配）").isNull();
            // 🔴 计划（03 §5 v1.13 / 卡 ⑩）说"表级 REVOKE 不撤列级"⇒ 本批实测**方向相反**：
            //    8.0.46 上撤表级会级联带走列级行。判据因此钉在**有效权限**（撤完必须改不动）上，
            //    存储布局只作读数记录 ⇒ ⛔ 拿"两处分开存"当安全保证；也⛔ 据此说脚本里的按列 REVOKE 是多余（那是纵深）
            s.executeUpdate("REVOKE UPDATE ON mall.ops_repair_plan FROM 'ops_writer_admin'@'%'");
            String afterTableRevoke = columnPrivileges("ops_writer_admin", "ops_repair_plan");
            assertDenied(errorOf("ops_writer_admin", writerAdminPwd,
                    "UPDATE mall.ops_repair_plan SET status=3 WHERE id=" + trapPlan), "ops_repair_plan");
            assertThat(afterTableRevoke)
                    .as("存储层读数：只撤表级后 COLUMN_PRIVILEGES 剩 %s（本版本 = 级联撤）",
                            afterTableRevoke.isEmpty() ? "零行" : afterTableRevoke).isEmpty();
            // 级联撤之后再来一次"按列 REVOKE"是 no-op ⇒ MySQL 报 1147「无此项授权」。
            //    这正是脚本 §0.2 只把 1141/1147/1403 列进容错、其余 RESIGNAL 的理由：幂等重跑要能吞掉这一类，
            //    ⛔ 但也只吞这一类（吞掉 1044/1146 就等于"当已撤销"）。这里把它显式测出来而不是 catch 掉。
            int secondRevokeErrno = -1;
            try {
                s.executeUpdate("REVOKE UPDATE (status) ON mall.ops_repair_plan FROM 'ops_writer_admin'@'%'");
            } catch (SQLException e) {
                secondRevokeErrno = e.getErrorCode();
            }
            assertThat(secondRevokeErrno)
                    .as("级联撤之后按列再撤的读数（-1 = 没报错，1147 = 「本就不存在」容错档）").isIn(-1, 1147);
            assertThat(columnPrivileges("ops_writer_admin", "ops_repair_plan"))
                    .as("两种方向下最终都必须干净").isEmpty();
        } catch (SQLException e) {
            throw new IllegalStateException("陷阱复现步骤失败：" + e.getMessage(), e);
        }
        long id = seedPlanViaWriter();
        assertThat(errorOf("ops_writer_admin", writerAdminPwd, "UPDATE mall.ops_repair_plan SET status=3 WHERE id=" + id))
                .as("撤干净之后同一条 SQL 必须回到 1142").matches("(1142|1143):.*");
    }

    private static long oneLong(String sql) {
        try (Connection c = root(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException("回读失败：" + e.getMessage(), e);
        }
    }

    private static String one(String sql) {
        try (Connection c = root(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) {
            throw new IllegalStateException("回读失败：" + e.getMessage(), e);
        }
    }

    private static long count(String sql) {
        return oneLong(sql);
    }
}
