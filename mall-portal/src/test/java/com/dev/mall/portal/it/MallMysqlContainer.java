package com.dev.mall.portal.it;

import org.testcontainers.containers.MySQLContainer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

/**
 * Q5 集成测试共用的 MySQL 容器，JVM 内单例：同一次 mvn 跑多个 IT 类只起一台库。
 *
 * 镜像与夹具与 T0 冒烟（ContainerSmokeIT）完全一致 —— 镜像必须是本地已有的标准短名，
 * 本机 Docker Hub 直连不通；夹具直接读仓库的 document/sql/*.sql，不往 test resources 复制一份。
 *
 * 🔴 这台容器与共享的 mall-mysql 无关：dump 里每张表都带 DROP TABLE IF EXISTS，
 * 跑在共享 mall 库上会清掉秒杀场次、订单与 ums_menu，所以断言一律对着容器里的独立库。
 */
final class MallMysqlContainer {

    static final List<String> SCHEMA_SCRIPTS = List.of(
            "mall.sql", "upgrade-seckill.sql", "upgrade-comment.sql", "upgrade-payment.sql",
            "upgrade-return-tracking.sql",
            // 🔴 批68：FAQ 语料（只 INSERT cms_help/cms_help_category，零 DDL ⇒ 不改表数）
            "upgrade-cms-help.sql",
            // 🔴 批76（A6.1 半 B）：`ums_risk_event`（T-56）—— 秒杀风控引擎命中后要写它，
            //    夹具里没有这张表 ⇒ 那几条 IT 会在 INSERT 上报 Table doesn't exist（那是夹具缺件，不是代码病）。
            //    ⚠️ admin 侧另有一份同名的清单，那边还要 T-55/T-57（视图）⇒ 那边的数是 83，⛔ 别把两处统一。
            "upgrade-t56.sql");

    /** T0 实测读数：MySQL 5.7 的 dump + 若干 upgrade 灌进 mysql:8.0 = 78 张表；🔴 批76 加 T-56 那张表 ⇒ <b>79</b> */
    private static final int EXPECTED_TABLES = 79;

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mall_it")
            .withUsername("mall_it")
            .withPassword("mall_it")
            // 整份 dump 作为一次请求发出，语句边界交给服务端解析：
            // 按 ';' 自己切会把含分号的中文商品描述切断（ContainerSmokeIT 同一条结论）
            .withUrlParam("allowMultiQueries", "true");

    private static volatile boolean schemaLoaded;

    private MallMysqlContainer() {
    }

    /** 起容器并灌四份 SQL，整个过程一台 JVM 只做一次；表数不等于 78 就说明夹具漂了，直接失败 */
    static void ensureSchemaLoaded() {
        if (schemaLoaded) {
            return;
        }
        synchronized (MallMysqlContainer.class) {
            if (schemaLoaded) {
                return;
            }
            MYSQL.start();
            try (Connection c = connect(); Statement s = c.createStatement()) {
                for (String script : SCHEMA_SCRIPTS) {
                    s.execute(readSql(script));
                    while (s.getMoreResults() || s.getUpdateCount() != -1) {
                        // 排空多结果集
                    }
                }
                int tables = tableCount(s);
                if (tables != EXPECTED_TABLES) {
                    throw new IllegalStateException(
                            "灌完 " + SCHEMA_SCRIPTS + " 后表数应为 " + EXPECTED_TABLES + "，实测 " + tables);
                }
            } catch (SQLException | IOException e) {
                throw new IllegalStateException("集成测试库初始化失败：" + e.getMessage(), e);
            }
            schemaLoaded = true;
        }
    }

    static Connection connect() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    static String jdbcUrl() {
        return MYSQL.getJdbcUrl();
    }

    static String username() {
        return MYSQL.getUsername();
    }

    static String password() {
        return MYSQL.getPassword();
    }

    /** 夹具与回读都走这条裸 JDBC，不经过被测的 MyBatis 映射 —— 断言要独立于被测实现 */
    static void update(String... statements) {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            for (String sql : statements) {
                s.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("夹具 SQL 执行失败: " + e.getMessage(), e);
        }
    }

    static long scalarLong(String sql) {
        try (Connection c = connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            if (!rs.next()) {
                throw new IllegalStateException("回读没有结果行: " + sql);
            }
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException("回读失败: " + e.getMessage(), e);
        }
    }

    /**
     * 与 {@link #scalarLong} 的差别只在"没有结果行"：这里回 null，让调用方的断言去报"那一行根本不存在"，
     * 而不是让工装先抛一个把判据盖掉的异常。
     */
    static String scalarString(String sql) {
        try (Connection c = connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) {
            throw new IllegalStateException("回读失败: " + e.getMessage(), e);
        }
    }

    /** 🔴 批60：从 private 收成包内可见 —— 负向夹具（{@link UnmigratedSchemaGuardIT}）要读同一批脚本，不复制第二份路径逻辑。 */
    static String readSql(String name) throws IOException {
        Path dir = null;
        for (Path candidate : List.of(Paths.get("..", "document", "sql"), Paths.get("document", "sql"))) {
            if (Files.isDirectory(candidate)) {
                dir = candidate;
                break;
            }
        }
        if (dir == null) {
            throw new IOException("找不到 document/sql 目录（surefire 的工作目录是模块目录还是仓库根？）");
        }
        return Files.readString(dir.resolve(name), StandardCharsets.UTF_8);
    }

    private static int tableCount(Statement s) throws SQLException {
        try (ResultSet rs = s.executeQuery(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()")) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
