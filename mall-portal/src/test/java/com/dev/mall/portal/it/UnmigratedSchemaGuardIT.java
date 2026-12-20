package com.dev.mall.portal.it;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 把「库没迁、代码按迁后写」这类故障变成测试能看见的问题——一台未迁移形态的负向夹具。
 *
 * 背景：MBG 生成的 {@code OmsOrderReturnApplyMapper.xml} 里 {@code Base_Column_List}
 * 末尾含 {@code company, company_no} 两列，而这两列只在 {@code document/sql/upgrade-return-tracking.sql}
 * 中加入（基线 dump 的建表段没有）。共享夹具 {@link MallMysqlContainer#SCHEMA_SCRIPTS} 一直灌着该脚本，
 * 所以其他 IT 全部通过也暴露不了"没执行过这条迁移的环境"会坏成什么样——后果是多条 C 端读路径直接报错。
 *
 * 本类一行 DDL 都不执行。它只做一件事：拿产品自己要跑的 SQL 文本
 * （从 classpath 上的 mapper XML 现读，不手抄，避免与实现漂移）分别打到两台库上——
 * 未迁移那台必须报 {@code Unknown column 'company_no'}，已迁移那台必须通过。
 * 两台库唯一差别就是那份迁移脚本，因此测的是"缺迁移"，不是"SQL 写错了"。
 */
@Tag("integration")
@DisplayName("未迁移形态负向夹具：缺 upgrade-return-tracking.sql 时产品 SQL 会打成什么样")
class UnmigratedSchemaGuardIT {

    /**
     * 生产尚未执行 upgrade-return-tracking.sql 时的库形态：包含 B-MT9-2a 的运费列迁移（否则列清单先撞
     * freight_refund_amount，测不到本类要证明的 company/company_no 缺列）。
     */
    private static final java.util.List<String> UNMIGRATED_SCRIPTS = java.util.List.of(
            "mall.sql", "upgrade-seckill.sql", "upgrade-comment.sql", "upgrade-payment.sql",
            "upgrade-merchant-mt9-return-freight.sql");

    private static final MySQLContainer<?> UNMIGRATED = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mall_unmigrated")
            .withUsername("mall_it")
            .withPassword("mall_it")
            .withUrlParam("allowMultiQueries", "true");

    private static boolean loaded;

    private static synchronized void ensureUnmigrated() {
        if (loaded) {
            return;
        }
        UNMIGRATED.start();
        try (Connection c = open(); Statement s = c.createStatement()) {
            for (String script : UNMIGRATED_SCRIPTS) {
                s.execute(MallMysqlContainer.readSql(script));
                while (s.getMoreResults() || s.getUpdateCount() != -1) {
                    // 排空多结果集（与共享夹具同一条处理）
                }
            }
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("未迁移夹具库初始化失败：" + e.getMessage(), e);
        }
        loaded = true;
    }

    private static Connection open() throws SQLException {
        return DriverManager.getConnection(UNMIGRATED.getJdbcUrl(), UNMIGRATED.getUsername(), UNMIGRATED.getPassword());
    }

    /** 某表在当前连接的库里拥有的指定列数；前置条件成立与否一律用它现查，不靠推断。 */
    private static int columnCount(Connection c, String table, String... columns) throws SQLException {
        String placeholders = String.join(",", java.util.Collections.nCopies(columns.length, "?"));
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM information_schema.columns"
                + " WHERE table_schema = DATABASE() AND table_name = ? AND column_name IN (" + placeholders + ")")) {
            ps.setString(1, table);
            for (int i = 0; i < columns.length; i++) {
                ps.setString(i + 2, columns[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : -1;
            }
        }
    }

    /** 从 classpath 上的资源读文本（mapper XML 在 mall-mbg / mall-portal 的 resources 里）。 */
    private static String readResource(String path) {
        try (InputStream in = UnmigratedSchemaGuardIT.class.getClassLoader().getResourceAsStream(path)) {
            assertThat(in).as("classpath 上应能找到 %s（改了位置就要同步本夹具）", path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读 " + path + " 失败：" + e.getMessage(), e);
        }
    }

    private static String xmlFragment(String resource, String tag, String id) {
        String xml = readResource(resource);
        int from = xml.indexOf("<" + tag + " id=\"" + id + "\"");
        assertThat(from).as("%s 里应能找到 <%s id=\"%s\">（改名/挪家就要同步）", resource, tag, id).isGreaterThan(-1);
        int to = xml.indexOf("</" + tag + ">", from);
        String body = xml.substring(xml.indexOf('>', from) + 1, to);
        return body.replaceAll("(?s)<!--.*?-->", "").trim();
    }

    private static String mbgBaseColumnList() {
        return xmlFragment("com/dev/mall/mapper/OmsOrderReturnApplyMapper.xml", "sql", "Base_Column_List");
    }

    /** 退款门那条 select 的**原文**；只把 #{} 绑参换成常量，列清单一个字节不动。 */
    private static String refundContextSelect() {
        return xmlFragment("dao/PortalPaymentDao.xml", "select", "selectRefundContext").replace("#{applyId}", "1");
    }

    private static void run(String jdbcUrl, String user, String pwd, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl, user, pwd); Statement s = c.createStatement()) {
            s.executeQuery(sql).close();
        }
    }

    @Test
    @DisplayName("前置自证：两台库只差那一份脚本，且这套检测法测得出「已迁移」（不是只会数 0）")
    void fixturesDifferOnlyByThatMigration() throws Exception {
        ensureUnmigrated();
        MallMysqlContainer.ensureSchemaLoaded();
        try (Connection unmigrated = open(); Connection migrated = MallMysqlContainer.connect()) {
            // 正向对照：同一套检测法在"确实迁过"的那台上必须数到 2——否则"未迁移数到 0"就是恒真断言
            assertThat(columnCount(migrated, "oms_order_return_apply", "company", "company_no"))
                    .as("共享夹具（含 upgrade-return-tracking.sql）应有两列").isEqualTo(2);
            assertThat(columnCount(unmigrated, "oms_order_return_apply", "company", "company_no"))
                    .as("未迁移夹具应零列").isZero();
            // B-MT9-2a 的运费列两边都在（它不在本类要测的那份迁移里）
            assertThat(columnCount(migrated, "oms_order_return_apply", "freight_refund_amount")).isEqualTo(1);
            assertThat(columnCount(unmigrated, "oms_order_return_apply", "freight_refund_amount")).isEqualTo(1);
            // 两边都该有的列（upgrade-payment.sql 加的），说明差别只落在被点名的那一份脚本上
            assertThat(columnCount(unmigrated, "oms_order_return_apply", "refund_status")).isEqualTo(1);
            assertThat(columnCount(migrated, "oms_order_return_apply", "refund_status")).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("MBG 通用读法只在未迁移库上必报 Unknown column；同一份 SQL 在已迁移库上过")
    void mbgBaseColumnListFailsOnlyWithoutTheMigration() {
        ensureUnmigrated();
        MallMysqlContainer.ensureSchemaLoaded();
        String sql = "SELECT " + mbgBaseColumnList() + " FROM oms_order_return_apply LIMIT 1";
        assertThat(sql).as("产品的列清单本就含这两列（批59 那张半径表的前提）").contains("company_no");

        assertThatCode(() -> run(MallMysqlContainer.jdbcUrl(), MallMysqlContainer.username(),
                MallMysqlContainer.password(), sql))
                .as("已迁移库：同一条 SQL 必须过").doesNotThrowAnyException();

        assertThatThrownBy(() -> run(UNMIGRATED.getJdbcUrl(), UNMIGRATED.getUsername(), UNMIGRATED.getPassword(), sql))
                .isInstanceOf(SQLException.class)
                // 实测到的 MySQL 行为：它只报第一个缺到的列（基线库列序里是 company，不是 company_no），
                //    所以断言只要求"缺列异常且指向这两列之一"；钉死具体列名反而会把真实故障误判成断言问题
                .hasMessageContaining("Unknown column").hasMessageContaining("company");
    }

    @Test
    @DisplayName("退款门那条 select 的原文在未迁移库上同样打穿（已迁移库过）")
    void refundContextQueryFailsWithoutTheMigration() {
        ensureUnmigrated();
        MallMysqlContainer.ensureSchemaLoaded();
        String sql = refundContextSelect();
        assertThat(sql).as("从 XML 现读的语句应含 a.company_no").contains("a.company_no");

        assertThatCode(() -> run(MallMysqlContainer.jdbcUrl(), MallMysqlContainer.username(),
                MallMysqlContainer.password(), sql)).doesNotThrowAnyException();
        assertThatThrownBy(() -> run(UNMIGRATED.getJdbcUrl(), UNMIGRATED.getUsername(), UNMIGRATED.getPassword(), sql))
                .isInstanceOf(SQLException.class).hasMessageContaining("Unknown column").hasMessageContaining("company");
    }

    @Test
    @DisplayName("正向对照：不点那两列的读法（后台列表形状）在未迁移库上照过 ⇒ 半径来自列清单不是整表")
    void explicitColumnListStillWorksOnUnmigrated() {
        ensureUnmigrated();
        assertThatCode(() -> run(UNMIGRATED.getJdbcUrl(), UNMIGRATED.getUsername(), UNMIGRATED.getPassword(),
                "SELECT id, member_username, status, return_amount FROM oms_order_return_apply LIMIT 1"))
                .as("不点那两列就必须能过（否则本类测的是别的东西）").doesNotThrowAnyException();
    }

    @Test
    @DisplayName("边界自证：本类零 DDL —— 迁移脚本只当文本核对（追加两列 + 回滚段 + 硬顺序都在纸面上）")
    void migrationScriptIsPaperOnly() {
        String script = readScript("upgrade-return-tracking.sql");
        assertThat(script).contains("ADD COLUMN `company`").contains("ADD COLUMN `company_no`")
                .contains("DROP COLUMN company_no").contains("ALGORITHM=INSTANT").contains("先回滚代码");
    }

    private static String readScript(String name) {
        try {
            return MallMysqlContainer.readSql(name);
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }
}
