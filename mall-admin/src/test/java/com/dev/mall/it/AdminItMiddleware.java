package com.dev.mall.it;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;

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
 * 上传链路用例要起的三样中间件：MySQL（含 mall.sql 夹具，Druid {@code initial-size=5} 是启动期 eager，绕不开）
 * + Redis（sa-token 会话）+ MinIO（被回显的那个对象存储）。
 *
 * <p>JVM 内单例 —— 一次 mvn 只起一套，与 {@code mall-portal} 的 {@code PortalItMiddleware}、
 * {@code mall-search} 的 {@code SearchItMiddleware} 同一形状。
 *
 * <p>🔴 镜像必须写本地已有的标准短名：本机 Docker Hub 直连不通，写成不存在的 tag 会当场触发拉取并失败。
 *
 * <p>🔴 MinIO 镜像<b>没有 HEALTHCHECK</b>（09-23 批8 实测：共享 {@code mall-minio} 的 {@code docker inspect} 健康字段是空串），
 * 所以这里的就绪判据是一次真 HTTP 请求而不是容器健康状态 —— 打的是它自己的 {@code /minio/health/live}。
 *
 * <p>🔴 这些容器与共享的 mall-mysql / mall-redis / mall-minio 无关：dump 里每张表都带 DROP TABLE IF EXISTS，
 * 跑在共享库上会清掉业务数据；桶也是容器里新建的，所以不需要还原、也没有可还原的账。
 */
final class AdminItMiddleware {

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mall_admin_it")
            .withUsername("mall_it")
            .withPassword("mall_it")
            // 整份 dump 一次发出，语句边界交给服务端解析：按 ';' 自己切会切断含分号的中文商品描述
            .withUrlParam("allowMultiQueries", "true");

    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);

    private static final GenericContainer<?> MINIO = new GenericContainer<>("minio/minio:RELEASE.2025-03-12T18-04-18Z")
            .withExposedPorts(9000)
            .withEnv("MINIO_ROOT_USER", "minioadmin")
            .withEnv("MINIO_ROOT_PASSWORD", "minioadmin")
            .withCommand("server /data")
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).forStatusCode(200));

    private static final List<String> SCHEMA_SCRIPTS = List.of(
            "mall.sql", "upgrade-seckill.sql", "upgrade-comment.sql", "upgrade-payment.sql",
            "upgrade-return-tracking.sql", "upgrade-es-sync-fail.sql",
            // 🔴 批68：FAQ 语料（只 INSERT，零 DDL ⇒ 本模块表数仍 79）
            "upgrade-cms-help.sql",
            // 🔴 批76a：`pms_comment` 的 T-54 六列（`ai_sentiment` 一族）。加它的理由是**夹具要与现库同形**：
            //    云机 dev 库按 D71 已执行过这份 DDL，而本批新写的列表查询直接 SELECT 那六列 ——
            //    夹具里没有它们，新 DAO 的 SQL 会在真 MySQL 上报 Unknown column（那是夹具缺件，不是代码病）。
            //    只加列、不建表 ⇒ EXPECTED_TABLES 仍 79。
            "upgrade-t54.sql",
            "upgrade-comment-suspicion.sql",   // 🔴 批257 第七列 ai_suspicion（admin 读面要用）
            // 🔴 批76（A6.1）：三份，**顺序不能换** ——
            //    T-55 建 `pms_comment_ai_aspect` 表、T-56 建 `ums_risk_event` 表、T-57 建两片 `v_ai_*` **视图**，
            //    而 `v_ai_comment_aspect` 是 SELECT FROM `pms_comment_ai_aspect` 的 ⇒ 少了 T-55 会在
            //    「建视图」那一步报 Table doesn't exist（本轮就是这么红的）。
            //    ⛔ 别以为视图不计数：tableCount 查的是 `information_schema.tables`，**视图也在里面**
            //    ⇒ 79 + 1(T-55) + 1(T-56) + 2(视图) = **83**。（portal 侧的对应数是 78 → 79，只多 T-56 那张表。）
            "upgrade-t55.sql", "upgrade-t56.sql", "upgrade-t57.sql",
            // 🔴 MO-M1（MallOps 线）：ops 九表，与 mall-portal 夹具同一份脚本、同一条理由（整份零 DROP ⇒ 安全）。
            //    ⛔ 同批不挂 `upgrade-ops-user.sql`（`mall.` 限定的表级授权在 `mall_admin_it` 里跑不动，
            //    实测 1227/1146 ⇒ 落点待拍，见 `Plan1/AUTOPILOT_STATE.md` §5-Q1）。
            "upgrade-ops-tables.sql",
            // 🔴 M9-fixtures（MO-D104-7b 收口批）：支付域事件台账 `ops_trade_event`，与 mall-portal 夹具同一份脚本、
            //    同一条理由（整份零 DROP ⇒ 安全）；表数 +1 ⇒ 92→**93**。授权面刻意不动：本表不进任何 GRANT 段
            //    （`ops_reader`/`ops_writer` 对它 1142 是判据，见 `OpsAccountGuardIT` T6 读数）。
            "upgrade-trade-event-ledger.sql");

    /**
     * 与 mall-portal 的 ContainerSmokeIT、mall-search 的 SearchItMiddleware 同一条实测读数：那份夹具是四份 SQL 灌完 = 78 张表。
     * 🔴 admin 多一份（批24 的 {@code upgrade-es-sync-fail.sql}）⇒ 本模块 79；🔴 批76 再加 2 表 + 2 视图 ⇒ <b>83</b>；
     * 🔴 MO-M1 加 ops 九表 ⇒ <b>92</b>；🔴 M9-fixtures 加 `ops_trade_event` ⇒ <b>93</b>。
     * <strong>别"顺手统一"成一个数</strong>：三个模块各自灌什么不一样，把三处改成同一个数就是拿断言去迁就当假设定。
     */
    private static final int EXPECTED_TABLES = 95;   // MO-M12wf：+ ops_workflow_run / ops_workflow_step

    private static volatile boolean started;

    private AdminItMiddleware() {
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
        REDIS.start();
        MINIO.start();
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

    static String redisHost() {
        return REDIS.getHost();
    }

    static int redisPort() {
        return REDIS.getMappedPort(6379);
    }

    /** 形如 http://localhost:49182 —— 注入给 {@code minio.endpoint}，断的就是回显串的 host 跟着它走 */
    static String minioEndpoint() {
        return "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000);
    }

    /**
     * 夹具用的裸连接（与 mall-portal 的 {@code MallMysqlContainer.connect()} 同一形状）：
     * 建/删夹具与回读断言都走它，<b>不经被测映射</b> —— 否则「代码坏了」与「夹具坏了」会互相顶罪。
     */
    static Connection connect() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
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
        // 🔴 必须显式 UTF-8：本机 JVM 默认字符集是 GBK，直接读会把中文灌成乱码
        return Files.readString(dir.resolve(name), StandardCharsets.UTF_8);
    }
}
