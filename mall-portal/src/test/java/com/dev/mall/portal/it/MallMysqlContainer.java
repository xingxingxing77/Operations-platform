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
 * 集成测试共用的 MySQL 容器，JVM 内单例：同一次构建跑多个 IT 类只起一台库。
 *
 * 镜像与夹具和冒烟测试 ContainerSmokeIT 完全一致——镜像必须是本地已有的标准短名（本机 Docker Hub 直连不通）；
 * 夹具直接读仓库的 document/sql/*.sql，不往 test resources 复制一份。
 *
 * 这台容器与开发用的共享 mall-mysql 无关：dump 里每张表都带 DROP TABLE IF EXISTS，
 * 跑在共享 mall 库上会清掉秒杀场次、订单与 ums_menu，所以断言一律对着容器里的独立库。
 */
final class MallMysqlContainer {

    static final List<String> SCHEMA_SCRIPTS = List.of(
            "mall.sql", "upgrade-seckill.sql", "upgrade-comment.sql", "upgrade-payment.sql",
            "upgrade-return-tracking.sql",
            // FAQ 语料（只 INSERT cms_help/cms_help_category，零 DDL，不改表数）
            "upgrade-cms-help.sql",
            // ums_risk_event（秒杀风控引擎命中后要写它）：夹具里没有这张表的话，
            //    相关 IT 会在 INSERT 上报 Table doesn't exist（那是夹具缺件，不是代码缺陷）。
            //    注意 admin 侧另有一份同名清单，那边还含两个视图脚本、表数是 83，两处清单不要强行统一。
            "upgrade-t56.sql",
            // pms_comment 的 AI 回写六列（ai_sentiment/ai_aspects/ai_keywords/ai_quality/ai_model/ai_analyze_time）。
            //    挂它不是为了跑业务链，而是评论 AI 补扫的候选 SQL 与盖章 SQL 都带 ai_analyze_time 条件——
            //    夹具库里没这六列的话，WHERE ai_analyze_time IS NULL 这类语句在容器里连"能否执行"都没被测过（只剩 mock 测过）。
            //    不要换挂其他升级脚本：这一份 §1/§3 是只读 SELECT、§2 是唯一有副作用的一段、
            //    §4 回滚保持注释态，整份零 DROP TABLE（只是 ALTER），表数不变，EXPECTED_TABLES 照旧。
            "upgrade-t54.sql",
            // 评价 AI 分析失败账 pms_comment_ai_fail_log（与 pms_es_sync_fail_log 同形制）。
            //    挂它是因为评价 AI 的 DAO+XML 有六条语句全部写在这张表上——夹具库里没有它，
            //    「语句在真 MySQL 上跑不跑得通」就只剩 mock 测过（与挂 upgrade-t54.sql 同一理由）。
            //    整份脚本零 DROP TABLE（只有 CREATE IF NOT EXISTS），安全进夹具；表数 +1。
            // 本脚本还含 pms_comment 的第七列 ai_suspicion（可疑评论回写面）。
            //    updateCommentAi 的 SET 里带了这一列，夹具库里没有就直接 Unknown column——那是夹具缺件，不是代码缺陷。
            //    这一段只有一条 ALTER、零 DROP，表数不变，EXPECTED_TABLES 照旧。
            "upgrade-comment-ai-fail.sql",
            // 这一份曾被上一条脚本误"顶掉"（那次是替换清单末条而不是追加，清单因此少一份脚本、表数少 1，
            //    portal 全部 IT 会在 ensureSchemaLoaded 当场抛错）。挂它的理由见 upgrade-comment-ai-fail.sql 那条批注。
            "upgrade-comment-suspicion.sql",
            // MallOps 运维域的九张 ops 表（document/sql/upgrade-ops-tables.sql）。
            //    整份零 DROP TABLE、只有 CREATE TABLE IF NOT EXISTS，夹具安全；表数 +9。
            //    注意没有挂 upgrade-ops-user.sql：那份是 mall. 限定的表级授权，在名为 mall_it 的
            //    夹具库里既没有 CREATE USER 权限（错误码 1227）也授不动不存在的表（错误码 1146）——
            //    这份授权脚本落在哪里尚未定，先不进夹具。
            "upgrade-ops-tables.sql",
            // 故障注入场景的 10 条种子数据（document/sql/ops-seed-faults.sql）。
            //    整份零 DDL（只有一条 INSERT ... SELECT，从 oms_order 取前 10 条 id），表数不变，EXPECTED_TABLES 不动。
            //    表上没有 scenario 唯一键，幂等靠逐行 NOT EXISTS 守卫
            //    （一次性容器里验证过：首跑 10 行 / 复跑仍 10 行 / 只有 5 条订单的库落 5 行）。
            "ops-seed-faults.sql",
            // 支付域事件表 ops_trade_event（兼事务性 Outbox）。
            //    整份零 DROP TABLE、只有 CREATE TABLE IF NOT EXISTS，夹具安全；表数 +1。
            //    ops 表契约的枚举数随之从九表改十表；
            //    原先各自灌库的 TradeEventOutboxIT / TradeEventReadApiIT 已随之移除，共享夹具从此是唯一来源。
            "upgrade-trade-event-ledger.sql",
            // R-P4-4：oms_order.submit_request_no + uk_member_submit_request_no（与现库同形；
            // OmsOrderMapper 的 insert/select 已带这一列，夹具缺列会让全部订单相关 IT 报 Unknown column）
            "upgrade-order-submit-request-no.sql",
            // B-MT1/B-MT2：商家主数据两表（ums_merchant/ums_merchant_user）+ ums_menu.realm；
            // B-MT2 的门户商品展示要 join ums_merchant 取店名，夹具缺这两张表会 Unknown table。
            "upgrade-merchant-mt1.sql",
            // B-MT6：商家操作审计日志 ums_merchant_audit_log（+1 表；共享 mall.sql 夹具同步表数）
            "upgrade-merchant-mt6.sql",
            // B-MT9-1：oms_order_return_apply.freight_refund_amount（只改列，不加表数；退款执行与读上下文会用它）
            "upgrade-merchant-mt9-return-freight.sql",
            // B-MT9-1 子集：ums_merchant 费率覆盖两列（只改列，不加表数；UmsMerchantMapper 的列清单已含这两列，
            // 门户 IT 缺列会在登录/商品查询报 Unknown column —— B-MT9-6 全量回归现证）
            "upgrade-merchant-mt9-merchant-rate.sql");

    /** 灌完脚本后的预期表数，随加入的脚本逐次累加：基线 dump = 78；
     *  加 ums_risk_event = 79；加 ums_member_ai_preference = 80；加 pms_comment_ai_fail_log = 81；
     *  加 ops 九表 = 90（OpsSchemaGuardIT 逐表点名核对形状）；加 ops_trade_event = 91（ops 契约从九表改十表）；
     *  加 ops_workflow_run / ops_workflow_step = 93（十二表）。改脚本清单必须同步这个数，否则夹具漂移当场失败。
     *  🔴 2026-11-08 剔除对话链：偏好链读/写口摘除后，it-fixture-member-ai-preference.sql 从灌库清单移除，
     *  表数 100 → 99（库表 ums_member_ai_preference 本身保留，删表另批走 D92 四步硬序）。
     *  🔴 2026-11-23 P4-2b 恢复轮：加 ops_alert_outbox = 100（P3-2 发件箱表，upgrade-ops-tables.sql §3.20，
     *  登记 schema-changes #31；P3-2 是纯 Python 批没跑 Java IT，夹具计数当时没跟，PointsLedgerIT 首跑现证）。
     *  🔴 2026-11-23 P5-1：加 ops_trace_span = 101（观测 trace span 表，upgrade-ops-tables.sql §3.21，
     *  登记 schema-changes #33；同批派生器/活体读数见 mall-ai 侧）。
     *  2026-12-12 F-P2 首跑现证：`ops_ai_rate_bucket` 加进来后应为 102（upgrade-ops-tables.sql §3.22，schema-changes #36；P5-1 之后新增，夹具计数当时没跟）。
     */
    private static final int EXPECTED_TABLES = 107;  // 改脚本清单必须同步这个数（沿革见上面逐批台账）；+2 = MT1 商家两表、+1 = MT6 审计表；MT9 运费列只改列不加表数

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

    /** 起容器并灌全部脚本，整个过程一台 JVM 只做一次；表数与预期不符就说明夹具漂了，直接失败 */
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
     * 而不是让工装先抛一个把断言意图盖掉的异常。
     */
    static String scalarString(String sql) {
        try (Connection c = connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) {
            throw new IllegalStateException("回读失败: " + e.getMessage(), e);
        }
    }

    /** 包内可见：负向夹具（{@link UnmigratedSchemaGuardIT}）要读同一批脚本，不复制第二份路径逻辑。 */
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
