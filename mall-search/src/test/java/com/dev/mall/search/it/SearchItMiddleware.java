package com.dev.mall.search.it;

import org.springframework.test.context.DynamicPropertyRegistry;

import org.testcontainers.containers.GenericContainer;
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
 * ES 链路用例要用的两样中间件：MySQL（含 mall.sql 夹具）+ Elasticsearch（带 IK 分词插件的本地镜像）。
 *
 * <p>JVM 内单例 —— 一次 mvn 只起一套，与 mall-portal 的 {@code MallMysqlContainer} 同一形状。
 *
 * <p>镜像必须写本地已有的标准短名：本机 Docker Hub 直连不通，写成本地没有的 tag 会当场触发拉取并失败。
 * ES 用 {@code mall-es-ik:8.12.0} 而不是官方 {@code elasticsearch:8.12.0} —— {@code EsProduct} 的 name/subTitle
 * 声明了 {@code analyzer = "ik_max_word"}，没有 IK 插件的镜像建索引即 400。
 *
 * <p>这两个容器与共享的 mall-mysql / mall-es 无关：dump 里每张表都带 DROP TABLE IF EXISTS，
 * 跑在共享库上会清掉业务数据，所以断言一律对着容器里的独立库。
 */
final class SearchItMiddleware {

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mall_search_it")
            .withUsername("mall_it")
            .withPassword("mall_it")
            // 整份 dump 一次发出，语句边界交给服务端解析：按 ';' 自己切会切断含分号的中文商品描述
            .withUrlParam("allowMultiQueries", "true");

    private static final GenericContainer<?> ES = new GenericContainer<>("mall-es-ik:8.12.0")
            .withExposedPorts(9200)
            .withEnv("discovery.type", "single-node")
            .withEnv("xpack.security.enabled", "false")
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m");

    private static final List<String> SCHEMA_SCRIPTS = List.of(
            "mall.sql", "upgrade-seckill.sql", "upgrade-comment.sql", "upgrade-payment.sql",
            "upgrade-return-tracking.sql",
            // FAQ 语料（只 INSERT，零 DDL ⇒ 表数仍 78）
            "upgrade-cms-help.sql",
            // B-MT1/B-MT2：商家主数据两表（+2 表）与 ums_menu.realm；搜索文档要 join ums_merchant 取店名
            "upgrade-merchant-mt1.sql",
            // B-MT6：商家操作审计日志（+1 表）
            "upgrade-merchant-mt6.sql");

    /** 灌完全部 SCHEMA_SCRIPTS 后库里的表数（与 mall-portal 的 ContainerSmokeIT 的实测读数一致）；+2 = MT1 商家两表、+1 = MT6 审计表 */
    private static final int EXPECTED_TABLES = 83;

    private static volatile boolean started;

    private SearchItMiddleware() {
    }

    static synchronized void start() {
        if (started) {
            return;
        }
        MYSQL.start();
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement s = c.createStatement()) {
            for (String script : SCHEMA_SCRIPTS) {
                s.execute(readSql(script));
                while (s.getMoreResults() || s.getUpdateCount() != -1) {
                    // 排空多结果集
                }
            }
            int tables;
            try (ResultSet rs = s.executeQuery(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()")) {
                rs.next();
                tables = rs.getInt(1);
            }
            if (tables != EXPECTED_TABLES) {
                throw new IllegalStateException("灌完 " + SCHEMA_SCRIPTS + " 后表数应为 " + EXPECTED_TABLES + "，实测 " + tables);
            }
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("集成测试库初始化失败：" + e.getMessage(), e);
        }
        ES.start();
        started = true;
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

    /**
     * 把本模块集成测试要用的连接信息一次性登记给 Spring。F-P2b：各测试类里重复的这套登记收在这里；
     * 额外要加的键由调用方自己补。
     */
    static void register(DynamicPropertyRegistry registry) {
        start();
        registry.add("spring.datasource.url", SearchItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", SearchItMiddleware::username);
        registry.add("spring.datasource.password", SearchItMiddleware::password);
        registry.add("spring.elasticsearch.uris", SearchItMiddleware::esUri);
    }

    /** 形如 http://localhost:32768 —— Spring 的 spring.elasticsearch.uris 要带 scheme */
    static String esUri() {
        return "http://" + ES.getHost() + ":" + ES.getMappedPort(9200);
    }

    static Connection connect() throws SQLException {
        return DriverManager.getConnection(jdbcUrl(), username(), password());
    }

    /** 夹具与回读都走这条裸 JDBC，不经过被测的 MyBatis 映射 —— 断言要独立于被测实现 */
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

    static String scalarString(String sql) {
        try (Connection c = connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            if (!rs.next()) {
                throw new IllegalStateException("回读没有结果行: " + sql);
            }
            return rs.getString(1);
        } catch (SQLException e) {
            throw new IllegalStateException("回读失败: " + e.getMessage(), e);
        }
    }

    static void update(String sql) {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("夹具 SQL 执行失败: " + e.getMessage(), e);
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
        if (dir == null) {
            throw new IOException("找不到 document/sql 目录（surefire 的工作目录是模块目录还是仓库根？）");
        }
        return Files.readString(dir.resolve(name), StandardCharsets.UTF_8);
    }
}
