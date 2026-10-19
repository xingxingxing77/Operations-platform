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
            "upgrade-t56.sql",
            // 🔴 批167：**T-54 那六列**（`pms_comment` 的 A5 回写面：`ai_sentiment/ai_aspects/ai_keywords/ai_quality/ai_model/ai_analyze_time`）。
            //    挂它不是为了跑业务链，而是批166 的补扫**候选 SQL 与盖章 SQL 就钉在 `ai_analyze_time` 上** ——
            //    夹具库里没这六列 ⇒ 那条 `WHERE ai_analyze_time IS NULL` 在容器里连"能不能执行"都没被测过（只被 mock 测过）。
            //    ⛔ 别改挂 `upgrade-t54.sql` 之外的 T-5x 包：这份脚本 §1/§3 是只读 SELECT、§2 是唯一有副作用的一段、
            //    §4 回滚**保持注释态**，整份零 `DROP TABLE` ⇒ 表数不变（它是 ALTER），所以 `EXPECTED_TABLES` 照旧。
            "upgrade-t54.sql",
            // 🔴 批142：T-53 那张 `ums_member_ai_preference` 的**建表段单独抽出来的夹具脚本**。
            //    ⛔ 不能把 DBA 包 `upgrade-member-ai-preference.sql` 直接挂进来 —— 它 §4 回滚段带
            //    `DROP TABLE IF EXISTS`，而本类的表数断言在**灌完全部脚本之后**才数 ⇒ 会"建 80 删 79"、
            //    断言照样绿而表不在（10-04 批141 现证，记 `plan/06` §12）。
            "it-fixture-member-ai-preference.sql",
            // 🔴 批200：批165 的**评价 AI 分析失败账** `pms_comment_ai_fail_log`（与 `pms_es_sync_fail_log` 同形制）。
            //    挂它是因为本批新写的 DAO+XML **六条语句全钉在这张表上** —— 夹具库里没有它，
            //    「语句在真 MySQL 上跑不跑得通」就只剩 mock 测过（同批167 挂 T-54 的理由）。
            //    整份脚本零 `DROP TABLE`（只有 CREATE IF NOT EXISTS）⇒ 安全进夹具；表数 +1。
            // 🔴 批257：T-54 那六列之外的**第七列 `ai_suspicion`**（可疑面回写面）。
            //    必须挂它：本批 `updateCommentAi` 的 SET 里加了这一列 ⇒ 夹具库里没有就直接
            //    `Unknown column` —— 那是夹具缺件，不是代码病（批167/批200 同一口径）。
            //    整份脚本只有 §2 一段 ALTER、零 DROP ⇒ 表数不变，`EXPECTED_TABLES` 照旧 81。
            "upgrade-comment-ai-fail.sql",
            // 🔴 批260 更正：上面这一行**曾被批257 顶掉**（那次是"替换末条"而不是"追加"⇒ 清单少一份脚本、
            //    表数 81→80，portal 全部 IT 在 `ensureSchemaLoaded` 当场抛）。挂它的原始理由照旧见上一条批注。
            "upgrade-comment-suspicion.sql",
            // 🔴 MO-M1（MallOps 线，卡面「夹具认识新脚本」）：ops 九表 `document/sql/upgrade-ops-tables.sql`。
            //    整份零 `DROP TABLE`、只有 `CREATE TABLE IF NOT EXISTS` ⇒ 夹具安全；表数 +9 ⇒ 81→**90**。
            //    ⛔ 同批**没挂** `upgrade-ops-user.sql`：那份是 `mall.` 限定的表级授权，在名为 `mall_it` 的
            //    夹具库里既没 `CREATE USER` 权限（实测 1227）也授不动不存在的表（实测 1146）——落点待拍，
            //    读数与三个选项见 `Plan1/AUTOPILOT_STATE.md` §5-Q1。
            "upgrade-ops-tables.sql",
            // 🔴 MO-M2（卡 M2 步骤 4）：故障注入台账的 **10 场景种子** `document/sql/ops-seed-faults.sql`。
            //    整份**零 DDL**（只有一条 `INSERT ... SELECT`，从 `oms_order` 取前 10 条 id）⇒ 表数不变，
            //    ⛔ `EXPECTED_TABLES` 保持 90（本行只多一份脚本）。表上**没有** scenario 唯一键
            //    ⇒ 幂等靠逐行 `NOT EXISTS` 守卫（一次性容器里干跑过：正跑 10 行 / 复跑仍 10 / 只 5 条订单的库落 5 行）。
            "ops-seed-faults.sql",
            // 🔴 M9-fixtures（MO-D104-7b 收口批）：支付域事件台账 `ops_trade_event`（兼事务性 Outbox）。
            //    整份零 `DROP TABLE`、只有 `CREATE TABLE IF NOT EXISTS` ⇒ 夹具安全；表数 +1 ⇒ 90→**91**。
            //    「ops 九表」契约枚数随之改**十表**（现库 2026-10-18 一手读数 = `ops_%` 10 张，本表 0 行）；
            //    两个自灌档（`TradeEventOutboxIT`/`TradeEventReadApiIT`）随本行退役，共享夹具从此是唯一来源。
            "upgrade-trade-event-ledger.sql");

    /** T0 实测读数：MySQL 5.7 的 dump + 若干 upgrade 灌进 mysql:8.0 = 78 张表；🔴 批76 加 T-56 那张表 ⇒ **79**；
     *  🔴 批142 加 T-53 那张表（抽出来的建表段夹具）⇒ **80**；🔴 批200 加批165 失败账那张表 ⇒ **81**；
     *  🔴 MO-M1 加 MallOps 的 ops 九表 ⇒ **90**（`OpsSchemaGuardIT` 逐表点名核对形状）；
     *  🔴 M9-fixtures 加 `ops_trade_event` ⇒ **91**（十表口径，守卫三处计数 9→10 同批）。
     *  🔴 MO-M12wf（2026-10-19）加 `ops_workflow_run` / `ops_workflow_step` ⇒ **93**（十二表口径，守卫三处计数 10→12 同批）。 */
    private static final int EXPECTED_TABLES = 93;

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
