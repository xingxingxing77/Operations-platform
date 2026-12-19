package com.dev.mall.it;

import org.springframework.test.context.DynamicPropertyRegistry;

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
 * 上传链路用例要起的三样中间件：MySQL（含 mall.sql 夹具，Druid {@code initial-size=5} 是启动期 eager 连接，绕不开）
 * + Redis（sa-token 会话）+ MinIO（上传回显用的那个对象存储）。
 *
 * <p>JVM 内单例 —— 一次 mvn 只起一套，与 {@code mall-portal} 的 {@code PortalItMiddleware}、
 * {@code mall-search} 的 {@code SearchItMiddleware} 同一形状。
 *
 * <p>镜像必须写本地已有的标准短名：本机 Docker Hub 直连不通，写成不存在的 tag 会当场触发拉取并失败。
 *
 * <p>MinIO 镜像没有 HEALTHCHECK（容器健康字段是空串），所以就绪等待用的是一次真实 HTTP 请求
 * 而不是容器健康状态 —— 打的是它自己的 {@code /minio/health/live}。
 *
 * <p>这些容器与本机共享的 mall-mysql / mall-redis / mall-minio 无关：dump 里每张表都带 DROP TABLE IF EXISTS，
 * 跑在共享库上会清掉业务数据；桶也是容器里新建的，不需要也不存在可还原的数据。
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
            // FAQ 语料：只 INSERT、零 DDL，不影响表数
            "upgrade-cms-help.sql",
            // `pms_comment` 的 AI 情感六列（`ai_sentiment` 一族）。加它的理由是夹具要与现库同形：
            //    开发/生产库已执行过这份 DDL，而评论列表查询直接 SELECT 那六列 ——
            //    夹具里没有它们，DAO 的 SQL 会在真 MySQL 上报 Unknown column（那是夹具缺件，不是代码病）。
            //    只加列、不建表 ⇒ 表数不变。
            "upgrade-t54.sql",
            "upgrade-comment-suspicion.sql",   // 第七列 ai_suspicion（admin 读面要用）
            // 三份脚本顺序不能换 ——
            //    upgrade-t55 建 `pms_comment_ai_aspect` 表、upgrade-t56 建 `ums_risk_event` 表、upgrade-t57 建两片 `v_ai_*` 视图，
            //    而 `v_ai_comment_aspect` 是 SELECT FROM `pms_comment_ai_aspect` 的 ⇒ 少了 upgrade-t55 会在
            //    「建视图」那一步报 Table doesn't exist。
            //    别以为视图不计数：EXPECTED_TABLES 查的是 `information_schema.tables`，视图也在里面。
            "upgrade-t55.sql", "upgrade-t56.sql", "upgrade-t57.sql",
            // ops 九表：与 mall-portal 夹具同一份脚本、同一条理由（整份零 DROP ⇒ 安全）。
            //    刻意不挂 `upgrade-ops-user.sql`：`mall.` 限定的表级授权在本测试库里跑不动（报 1227/1146）。
            "upgrade-ops-tables.sql",
            // 支付域事件表 `ops_trade_event`：与 mall-portal 夹具同一份脚本、同一条理由（整份零 DROP ⇒ 安全）。
            //    授权面刻意不动：本表不进任何 GRANT 段 —— `ops_reader`/`ops_writer` 对它无权限（错误码 1142）
            //    由 OpsAccountGuardIT 单独验证。
            "upgrade-trade-event-ledger.sql",
            // R-P4-4：oms_order.submit_request_no + 唯一索引（与 portal 夹具同一条理由，OmsOrderMapper 已带这列）
            "upgrade-order-submit-request-no.sql",
            // B-MT1：商家两表 ums_merchant / ums_merchant_user + ums_menu.realm（+2 表，见 EXPECTED_TABLES）
            "upgrade-merchant-mt1.sql",
            // B-MT6：商家操作审计日志 ums_merchant_audit_log（+1 表，见 EXPECTED_TABLES）
            "upgrade-merchant-mt6.sql",
            // B-MT9-1：结算/佣金/提现 9 表 + ums_merchant 费率覆盖两列（+9 表，见 EXPECTED_TABLES）
            "upgrade-merchant-mt9-settlement.sql",
            // B-MT9-1：oms_order_return_apply.freight_refund_amount（只改列，不加表数）
            "upgrade-merchant-mt9-return-freight.sql");

    /**
     * 灌完全部脚本后的期望表数（含视图）。三个模块各自的夹具不一样，期望值也各自独立：
     * mall-portal 的夹具灌完是 78 张表，admin 在此之上多了 ES 同步失败表（+1）、
     * 评论 AI 的 2 表 + 2 视图（+4）、ops 十表（+10）、`ops_trade_event`（+1）。
     * 🔴 2026-11-23 P4-2b 恢复轮：加 ops_alert_outbox = 103（P3-2 发件箱表，upgrade-ops-tables.sql §3.20，
     * 登记 schema-changes #31；P3-2 是纯 Python 批没跑 Java IT，夹具计数当时没跟，portal 侧 PointsLedgerIT 首跑现证）。
     * 🔴 2026-11-23 P5-1：加 ops_trace_span = 104（观测 trace span 表，upgrade-ops-tables.sql §3.21，登记 #33）。
     * <strong>别“顺手统一”成一个数</strong>：三个模块各自灌什么不一样，把三处改成同一个数就是拿断言去迁就假设。
     * 2026-12-12 F-P2 首跑现证：`ops_ai_rate_bucket` 加进来后应为 105（upgrade-ops-tables.sql §3.22，schema-changes #36；P5-1 之后新增，夹具计数当时没跟）。
     * 2026-12-15 B-MT1：`upgrade-merchant-mt1.sql` 建 ums_merchant / ums_merchant_user 两表（+2）⇒ 107；
     *   `ums_menu.realm` 是改表不加表数。
     * 2026-12-17 B-MT6：`upgrade-merchant-mt6.sql` 建 ums_merchant_audit_log（+1）⇒ 110。
     * 2026-12-19 B-MT9-1：`upgrade-merchant-mt9-settlement.sql` 建 9 张结算表（+9）⇒ 119；return-freight 只改列不加表数。
     */
    private static final int EXPECTED_TABLES = 119;  // 改脚本清单必须同步这个数（沿革见上面逐批台账与 mall-portal 同名清单）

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

    /**
     * 把本模块集成测试要用的连接信息一次性登记给 Spring（地址、账号、中间件端口）。
     * 试点批 F-P2a：各测试类里重复 6~12 行的这套登记收在这里；额外要加的键由调用方自己补。
     */
    static void register(DynamicPropertyRegistry registry) {
        start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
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

    /** 形如 http://localhost:49182 —— 注入给 {@code minio.endpoint}，保证上传回显串的 host 跟着它走 */
    static String minioEndpoint() {
        return "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000);
    }

    /**
     * 夹具用的裸连接（与 mall-portal 的 {@code MallMysqlContainer.connect()} 同一形状）：
     * 建/删夹具与回读断言都走它，<b>不经过被测代码的数据访问路径</b> —— 否则“代码坏了”与“夹具坏了”会互相顶罪。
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
        // 必须显式 UTF-8：本机 JVM 默认字符集是 GBK，直接读会把中文灌成乱码
        return Files.readString(dir.resolve(name), StandardCharsets.UTF_8);
    }
}
