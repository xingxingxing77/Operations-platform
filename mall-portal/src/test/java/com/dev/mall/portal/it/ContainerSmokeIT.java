package com.dev.mall.portal.it;

import com.rabbitmq.client.ConnectionFactory;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 阶段六 T0 门禁：三个中间件容器能起，并且各跑通一条真实往返。
 *
 * 刻意不起 Spring 上下文 —— 本类只回答「容器与镜像这一层行不行」，
 * 上下文对着容器的装配留给 B6（那里还要先建表，否则 portal 的 @Scheduled 扫描任务会在空库上报错）。
 * 冒烟不过，阶段六后续用例一律不开工。
 */
@Tag("integration")
@Testcontainers
class ContainerSmokeIT {

    /** 标准短名，全部已在本地：写成本地没有的 tag 会当场触发拉取，而本机 Docker Hub 直连不通 */
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mall")
            .withUsername("mall_it")
            .withPassword("mall_it")
            // 整份 dump 要作为一次请求发出（语句边界交给服务端解析），见 executeScript
            .withUrlParam("allowMultiQueries", "true");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.9.11-management");

    @Test
    void mysqlRoundTrip() throws Exception {
        assertThat(MYSQL.isRunning()).isTrue();
        try (Connection c = driverConnect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT 1")) {
                rs.next();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
            assertThat(versionOf(c)).startsWith("8.");
        }
    }

    @Test
    void redisPingRoundTrip() {
        assertThat(REDIS.isRunning()).isTrue();
        RedisClient client = RedisClient.create(RedisURI.builder()
                .withHost(REDIS.getHost())
                .withPort(REDIS.getMappedPort(6379))
                .build());
        try (StatefulRedisConnection<String, String> conn = client.connect()) {
            assertThat(conn.sync().ping()).isEqualTo("PONG");
        } finally {
            client.shutdown();
        }
    }

    @Test
    void rabbitChannelRoundTrip() throws Exception {
        assertThat(RABBIT.isRunning()).isTrue();
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getAmqpPort());
        factory.setUsername(RABBIT.getAdminUsername());
        factory.setPassword(RABBIT.getAdminPassword());
        // vhost 用容器默认的 /：主配置里的 /mall 是共享实例上的 vhost，新容器里没有
        factory.setVirtualHost("/");
        try (com.rabbitmq.client.Connection conn = factory.newConnection();
             com.rabbitmq.client.Channel channel = conn.createChannel()) {
            assertThat(channel.isOpen()).isTrue();
            channel.queueDeclare("it-smoke-q", false, false, false, null);
            assertThat(channel.queueDeclarePassive("it-smoke-q").getQueue()).isEqualTo("it-smoke-q");
        }
    }

    /**
     * 阶段六最大的可行性风险就是这份 5.7 导出能不能灌进 8.0 容器，所以把它放进 T0 而不是等业务用例。
     * 表数与命名空间必须和在跑的 mall 库一致（78 = dump 的 76 + 本计划三份 upgrade 的 2 张秒杀表）。
     */
    @Test
    void repositorySchemaLoadsIntoMysql8() throws Exception {
        try (Connection c = driverConnect(); Statement s = c.createStatement()) {
            // 🔴 2026-10-21 合跑暴露：本类另一格会把 ops DDL 灌进**同一个** mall 容器 ⇒ 表数断言被它污染的
            //    78+11=89。先清空本库再灌自己的六份脚本，断言才只量这六份（跨格隔离，⛔ 改期望值凑绿）。
            dropAllTables(s);
            for (String file : List.of("mall.sql", "upgrade-seckill.sql", "upgrade-comment.sql", "upgrade-payment.sql",
                    "upgrade-return-tracking.sql", "upgrade-cms-help.sql")) {
                executeScript(s, readSql(file));
            }
            assertThat(tableCount(s)).isEqualTo(78);
            for (String t : List.of("pms_sku_stock", "oms_order", "sms_flash_promotion_session",
                    "sms_flash_promotion_product_relation", "oms_seckill_purchase", "oms_seckill_stock_audit")) {
                assertThat(hasTable(s, t)).as("表 %s 应存在", t).isTrue();
            }
            // 🔴 批68：FAQ 语料只 INSERT、不建表 ⇒ 表数不变（78），但 内容 必须真灌进来 ——
            //    不点名 upgrade-cms-help.sql 的后果正是「dev 有 FAQ、IT 库没有」而那条 faq 召回看着像通过（规格 §5）。
            assertThat(countOf(s, "SELECT COUNT(*) FROM cms_help_category")).as("FAQ 分类").isEqualTo(5);
            assertThat(countOf(s, "SELECT COUNT(*) FROM cms_help WHERE show_status = 1")).as("FAQ 展示中条目").isEqualTo(16);
            assertThat(countOf(s, "SELECT COUNT(*) FROM cms_help_category WHERE help_count IS NULL"))
                    .as("help_count 回填（不应留 NULL）").isZero();
        }
    }

    /**
     * 🔴 M9-fixtures 收口批：`ops_trade_event`（MO-D104-7b）进**共享夹具**后的点名断言。
     * 两半各有牙：上半在裸 8.0 容器里真灌这份 DDL 并逐列点名形状（脚本坏了当场红）；
     * 下半钉共享清单必须含这一行 —— 摘掉 {@code MallMysqlContainer.SCHEMA_SCRIPTS} 里那条
     * ⇒ 这半红，且 portal/admin 全部 IT 的表数断言（90→91 / 92→93）跟着红（漏点名 = 判据恒真，本仓踩过）。
     */
    @Test
    void tradeEventLedgerBuildsAndIsHookedIntoSharedFixture() throws Exception {
        assertThat(MYSQL.isRunning()).isTrue();
        try (Connection c = driverConnect(); Statement s = c.createStatement()) {
            executeScript(s, readSql("upgrade-trade-event-ledger.sql"));
            assertThat(hasTable(s, "ops_trade_event")).as("ops_trade_event 应存在（03 §3.10）").isTrue();
            assertThat(countOf(s, "SELECT COUNT(*) FROM information_schema.statistics"
                    + " WHERE table_schema = DATABASE() AND table_name = 'ops_trade_event'"
                    + " AND index_name = 'uk_trade_event_idempotency' AND non_unique = 0"))
                    .as("幂等唯一键 uk_trade_event_idempotency").isEqualTo(1);
            assertThat(countOf(s, "SELECT COUNT(*) FROM information_schema.columns"
                    + " WHERE table_schema = DATABASE() AND table_name = 'ops_trade_event'"
                    + " AND collation_name = 'utf8mb4_unicode_ci' AND character_set_name = 'utf8mb4'"
                    + " AND character_set_name IS NOT NULL"))
                    .as("字符串列全部显式 utf8mb4_unicode_ci（OpsRoutineBehaviorIT 的 DISTINCT 排序规则子查询只许一种）")
                    .isEqualTo(5);
        }
        assertThat(MallMysqlContainer.SCHEMA_SCRIPTS).as("共享夹具必须点名这份脚本")
                .contains("upgrade-trade-event-ledger.sql");
    }

    /**
     * 🔴 MO-M12wf（2026-10-19）：M12 工作流两表进**共享夹具**后的点名断言（形制照 `ops_trade_event` 那半）。
     * 两半各有牙：上半在裸 8.0 容器里真灌 `upgrade-ops-tables.sql` 并逐项点名形状（唯一键/字符序）；
     * 下半钉共享清单必须含这份脚本 —— 摘掉那条 ⇒ 全部 IT 的表数断言（91→93 / 93→95）跟着红。
     */
    @Test
    void workflowTablesBuildAndAreHookedIntoSharedFixture() throws Exception {
        assertThat(MYSQL.isRunning()).isTrue();
        try (Connection c = driverConnect(); Statement s = c.createStatement()) {
            executeScript(s, readSql("upgrade-ops-tables.sql"));
            assertThat(hasTable(s, "ops_workflow_run")).as("ops_workflow_run 应存在（03 §3.11）").isTrue();
            assertThat(hasTable(s, "ops_workflow_step")).as("ops_workflow_step 应存在（03 §3.12）").isTrue();
            assertThat(countOf(s, "SELECT COUNT(*) FROM information_schema.statistics"
                    + " WHERE table_schema = DATABASE() AND table_name = 'ops_workflow_run'"
                    + " AND index_name = 'uk_ops_wf_run_no' AND non_unique = 0"))
                    .as("运行号唯一键 uk_ops_wf_run_no").isEqualTo(1);
            // 注意 statistics 是「一索引一列一行」⇒ 数索引要 DISTINCT（uk_ops_wf_step 是两列 ⇒ 2 行）
            assertThat(countOf(s, "SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics"
                    + " WHERE table_schema = DATABASE() AND table_name = 'ops_workflow_step'"
                    + " AND index_name IN ('uk_ops_wf_step', 'uk_ops_wf_step_idem') AND non_unique = 0"))
                    .as("步骤账两个唯一键（run+step / 幂等键）").isEqualTo(2);
            assertThat(countOf(s, "SELECT COUNT(*) FROM information_schema.columns"
                    + " WHERE table_schema = DATABASE() AND table_name IN ('ops_workflow_run','ops_workflow_step')"
                    + " AND collation_name IS NOT NULL AND collation_name <> 'utf8mb4_unicode_ci'"))
                    .as("两表字符串列必须一律 utf8mb4_unicode_ci（与其余 ops 表同字符序）").isZero();
        }
        assertThat(MallMysqlContainer.SCHEMA_SCRIPTS).as("共享夹具必须点名 ops DDL 这份脚本")
                .contains("upgrade-ops-tables.sql");
    }

    /**
     * 整脚本一次发出去，靠服务端解析语句边界。
     * 不按 ';' 自己切是因为 dump 里的 INSERT 值中含分号（商品描述），朴素切分会把语句切坏。
     */
    private static void executeScript(Statement s, String sql) throws Exception {
        s.execute(sql);
        while (s.getMoreResults() || s.getUpdateCount() != -1) {
            // 排空多结果集
        }
    }

    private static String readSql(String name) throws IOException {
        Path dir = null;
        for (Path candidate : List.of(Paths.get("..", "document", "sql"), Paths.get("document", "sql"))) {
            if (Files.isDirectory(candidate)) {
                dir = candidate;
                break;
            }
        }
        assertThat(dir).as("找不到 document/sql 目录（测试从模块目录还是仓库根跑）").isNotNull();
        return Files.readString(dir.resolve(name), StandardCharsets.UTF_8);
    }

    private static Connection driverConnect() throws Exception {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    private static String versionOf(Connection c) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT VERSION()")) {
            rs.next();
            return rs.getString(1);
        }
    }

    /** 清空本容器当前库的全部表（跨格隔离用；⛔ 只跑在 Testcontainers 的一次性库上）。 */
    private static void dropAllTables(Statement s) throws Exception {
        List<String> tables = new java.util.ArrayList<>();
        try (ResultSet rs = s.executeQuery(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE()")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        s.execute("SET FOREIGN_KEY_CHECKS = 0");
        try {
            for (String table : tables) {
                s.execute("DROP TABLE IF EXISTS `" + table + "`");
            }
        } finally {
            s.execute("SET FOREIGN_KEY_CHECKS = 1");
        }
    }

    private static int tableCount(Statement s) throws Exception {
        try (ResultSet rs = s.executeQuery(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static int countOf(Statement s, String sql) throws Exception {
        try (ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static boolean hasTable(Statement s, String table) throws Exception {
        try (ResultSet rs = s.executeQuery(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = '"
                        + table + "'")) {
            rs.next();
            return rs.getInt(1) == 1;
        }
    }
}
