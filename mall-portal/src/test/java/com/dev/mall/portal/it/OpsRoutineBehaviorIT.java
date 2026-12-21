package com.dev.mall.portal.it;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运维诊断存储例程的行为守护测试：验证 ops_run_lifecycle / ops_event_append / ops_budget_apply /
 * ops_plan_transition / ops_approve_plan / ops_request_cancel 六枚过程与函数 ops_compute_command_digest
 * 的行为结果与逐过程事务边界——每个过程写了什么、体内是否自带事务控制语句、调用方回滚时写入是否整体消失。
 *
 * <p>夹具形态与 {@code OpsAccountGuardIT} 相同：专用 Testcontainers 守卫容器（库名必须叫 {@code mall}，
 * 两份脚本是 {@code mall.} 限定的），root 通过容器内的 {@code mysql} CLI 灌 {@code upgrade-ops-user.sql}
 * （脚本含 {@code DELIMITER $$}，走 JDBC 整份灌入会失败）。
 *
 * <p>账号身份：所有 CALL 都用真实运行账号（{@code ops_writer} / {@code ops_writer_admin}）。
 * {@code ops_lock_execution_auth} 用容器自带的 {@code mall_it} 当 portal 应用账号的替身
 * （库级 ALL 权限天然含 EXECUTE）；该替身的权限形状不代表产品事实。
 *
 * <p>断言有效性验证：过程定义已在真实库与 git 脚本里，因此削弱对象只针对本守卫容器——
 * 把某枚过程 DROP 后换上「同一具身体、只摘一条守卫」的削弱版（{@link #mutateAndRestore}），
 * 此时原断言必须失败，否则断言就是无条件成立的。还原后按字节回读 sha256 必须与起点相等；
 * EXECUTE 授权照 {@code mysql.procs_priv} 原样补回（MySQL 8.0.46：DROP 例程会连带它的 EXECUTE
 * 一起消失，漏补则之后任何调用报 1370，读出来像「守卫更严了」）。
 *
 * <p>口令由本类随机生成、只存在于进程内：不写文件、不进断言消息、不进日志。
 */
@Tag("integration")
@DisplayName("MO-M1e ops 六过程一函数行为与逐过程事务边界（专属守卫容器 + 真实运行账号）")
class OpsRoutineBehaviorIT {

    private static final String TABLE_SCRIPT = "upgrade-ops-tables.sql";
    private static final String USER_SCRIPT = "upgrade-ops-user.sql";
    private static final String PWD_PLACEHOLDER = "'<运行时注入>'";

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mall")
            .withUsername("mall_it")
            .withPassword("mall_it")
            .withUrlParam("allowMultiQueries", "true");

    /** 在册函数的名字（各过程不再另列常量：在册清单由 {@link #everyListedRoutineHasOneCallReading()} 直接从 information_schema 统计）。 */
    private static final String FUNC = "ops_compute_command_digest";

    /** 种子计数器：run / plan 都有「一个 incident 只能有一条活动行」的唯一键 ⇒ 每枚种子都要新的 incident_id。 */
    private static final AtomicInteger SEED = new AtomicInteger(5000);

    /** 摘要样本的共同底：params 里金额一律用十进制字符串（十进制标度只在这一路参与编码）。 */
    private static final String BASE_PARAMS =
            q0("{\"order_id\":1,\"amount\":\"99.10\",\"currency\":\"CNY\"}");

    private static String readerPwd;
    private static String writerPwd;
    private static String writerAdminPwd;
    private static String definerPwd;
    private static String rootPw;
    private static boolean provisioned;

    /**
     * 脚本刚灌完、未做任何环境改动时采集的一次性读数（在 {@code @BeforeAll} 里采）。
     * 历史上这里还要先校正库默认再重灌才能量到过程行为，这两步已撤：交付脚本已把字符序钉在对象自身上
     * （11 枚字符串形参 + 1 枚函数返回值 + 35 枚字符串局部变量 = 47 处显式钉），守卫容器的库默认保持镜像默认
     * {@code utf8mb4_0900_ai_ci}：库默认与目标排序规则不同的环境才能量出钉子是否生效，读数才是可移植的。
     */
    private static String shippedDbDefaultCollation;
    private static String shippedRoutineCollation;
    /** 回归用例的决定性读数：形参/返回值的排序规则（只看 COLLATION_CONNECTION 会漏掉它，误判「对象可用」）。 */
    private static String shippedParamCollation;
    private static String shippedColumnCollation;
    private static String shippedAppendError;
    private static String shippedAppendErrorAsRoot;
    private static String shippedOpFiveError;
    private static String shippedMissingExecAuthCode;
    private static String shippedMissingExecAuthOk;
    private static String shippedMissingExecFrozenPlan;
    /** 字符串形参 + 函数返回值的枚数（需要钉字符序的对象集合；只数 ROUTINES 会漏掉返回值那一枚）。 */
    private static String shippedStringInterfaceCount;
    /** 与 {@code ops_%} 列排序规则不同值的接口枚数 —— 修复后必须为 0（修复前 = 12 全不一致）。 */
    private static String shippedCollationMismatchCount;
    /** ops 表列上出现过的 collation 集合（新表 DDL 没钉 COLLATE 时会有 ≥2 种，照实打点）。 */
    private static String shippedOpsColumnCollations;

    /** 过程体内出现即算「自己管事务」的语句；只统计剥掉注释之后的命中。 */
    private static final Pattern TXN_STMT = Pattern.compile(
            "\\b(START[ \\t\\n\\r]+TRANSACTION|\\bCOMMIT\\b|\\bROLLBACK\\b|\\bSAVEPOINT\\b|SET[ \\t\\n\\r]+autocommit)\\b",
            Pattern.CASE_INSENSITIVE);

    @BeforeAll
    static synchronized void provision() {
        if (provisioned) {
            return;
        }
        MYSQL.start();
        try {
            applyBusinessSchema();
            shippedDbDefaultCollation = scalar("SELECT DEFAULT_COLLATION_NAME FROM information_schema.SCHEMATA"
                    + " WHERE SCHEMA_NAME='mall'");
            applyUserScriptWithFreshPasswords();
            collectShippedStateDefectReadings();
        } catch (SQLException | java.io.IOException e) {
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
        definerPwd = null;
        rootPw = null;
    }

    /** 业务表 + ops 全部表：授权与过程引用的对象必须真实存在，否则报 1146（表不存在），会被误读成行为被拒。 */
    private static void applyBusinessSchema() throws SQLException, java.io.IOException {
        List<String> scripts = new ArrayList<>(MallMysqlContainer.SCHEMA_SCRIPTS);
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
            // 枚数沿革：9 → 10（ops_trade_event）→ 12（工作流两表）→ 19（2026-10-26 现测）→ 21（P3-2 alert_outbox / P5-1 trace_span）
            //            → 22（§3.22 ops_ai_rate_bucket，schema-changes #36；2026-12-12 F-P2 合跑现证）。
            // 后 9 张 = 只增/状态机/派生类，无 update_time（OpsSchemaGuardIT 那条「id/create_time/update_time = 12」
            // 是**形状计数**不是表数，仍成立）：ops_trade_fact / ops_message_attempt / ops_observation_snapshot /
            // ops_job_heartbeat / ops_evidence_backlog / ops_detect_cursor / ops_trace_link / ops_alert_outbox / ops_trace_span。
            assertThat(tableCount(s, "ops_%")).as("ops 二十二表在位（含 P3-2 alert_outbox / P5-1 trace_span / §3.22 ops_ai_rate_bucket；真源=%s）", TABLE_SCRIPT).isEqualTo(22);
        }
    }

    /**
     * root 候选口令（Testcontainers 的 MySQL 镜像 root 口令取值随版本不同，照 {@code AiQueryGateAuditIT} 试两条）。
     * 两个候选都不通就立即失败：不许退回「拿主账号当 ops 账号」——那会让所有真实账号的权限断言失去意义。
     */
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

    private static Connection as(String user, String password) throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), user, password);
    }

    /** 以真实账号做一次 CALL，返回「错误码/SQLState:消息」；跑通返回 null。 */
    private static String errorOfCall(String user, String pwd, String routine, String... literalArgs) {
        try (Connection c = as(user, pwd)) {
            call(c, routine, literalArgs);
            return null;
        } catch (SQLException e) {
            return e.getErrorCode() + "/" + e.getSQLState() + ":" + trim(e.getMessage(), 300);
        }
    }

    /**
     * 采集「脚本刚灌完」状态下的各处回归读数（必须先于任何环境改动；本类已没有环境改动这一步，
     * 采集点 = 脚本灌完的那一刻）。
     * 领取那一路不含「列 vs 入参」的字符串比较，修复前后都跑得动，用它证明调用链本身可用。
     */
    private static void collectShippedStateDefectReadings() throws SQLException {
        shippedRoutineCollation = scalar("SELECT GROUP_CONCAT(DISTINCT COLLATION_CONNECTION)"
                + " FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall'");
        shippedParamCollation = scalar("SELECT COALESCE(GROUP_CONCAT(DISTINCT COLLATION_NAME),'(无字符形参)')"
                + " FROM information_schema.PARAMETERS WHERE SPECIFIC_SCHEMA='mall'");
        // 同批采集的另外两件：字符串接口枚数 + 与 ops 列排序规则不一致的接口枚数（只量 COLLATION_CONNECTION 就宣布
        //    「对象可用」是误判，决定性列是 PARAMETERS.COLLATION_NAME；且只数例程枚数会漏返回值那一枚）
        shippedStringInterfaceCount = scalar("SELECT COUNT(*) FROM information_schema.PARAMETERS"
                + " WHERE SPECIFIC_SCHEMA='mall' AND COLLATION_NAME IS NOT NULL");
        shippedCollationMismatchCount = scalar("SELECT COUNT(*) FROM information_schema.PARAMETERS pa"
                + " WHERE pa.SPECIFIC_SCHEMA='mall' AND pa.COLLATION_NAME IS NOT NULL"
                + " AND pa.COLLATION_NAME NOT IN (SELECT DISTINCT co.COLLATION_NAME FROM information_schema.COLUMNS co"
                + "                                    WHERE co.TABLE_SCHEMA='mall' AND co.TABLE_NAME LIKE 'ops\\_%'"
                + "                                      AND co.COLLATION_NAME IS NOT NULL)");
        // 🔴 2026-10-26：ops 列上的 collation **本来就不是一种** —— `ops_trace_link` 的 4 个 trace/span id
        // 是 `CHARACTER SET ascii COLLATE ascii_bin`（刻意：十六进制 id 精确定长比较，见 upgrade-ops-tables.sql:494-500），
        // 于是原来的 `<> (SELECT DISTINCT …)` 会因「子查询多行」直接炸。这里改成 NOT IN 集合并把集合本身读出来：
        // 语义仍是「接口字符序是否落在 ops 列的集合里」，集合照实打点（⛔ 不是把差异藏起来，也⛔ 不要把 ascii_bin 洗成 unicode_ci）。
        shippedOpsColumnCollations = scalar("SELECT COALESCE(GROUP_CONCAT(DISTINCT COLLATION_NAME),'(无)')"
                + " FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='mall'"
                + " AND TABLE_NAME LIKE 'ops\\_%' AND COLLATION_NAME IS NOT NULL");
        shippedColumnCollation = scalar("SELECT GROUP_CONCAT(DISTINCT COLLATION_NAME)"
                + " FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='mall'"
                + " AND TABLE_NAME='ops_diagnosis_run' AND COLUMN_NAME='worker_owner'");
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code"))
                .as("交付态：领取那一路先跑得通，后面那发 append 的读数才说明得了位置")
                .isEqualTo("CLAIMED");
        shippedAppendError = errorOfCall("ops_writer", writerPwd, "ops_event_append",
                q1(run), q("worker-A"), "1", q("probe.message"), q("agent"), "NULL", q("{}"));
        // 同一条 CALL 换成 root 再发一次：1267 与账号无关，可排除「权限没授到」这一类误归因
        shippedAppendErrorAsRoot = errorOfCall("root", rootPw, "ops_event_append",
                q1(run), q("worker-A"), "1", q("probe.message"), q("agent"), "NULL", q("{}"));
        long run2 = newRun();
        shippedOpFiveError = errorOfCall("ops_writer", writerPwd, "ops_budget_apply",
                ba(run2, 0, 5, "NULL", "2.0000", "pt-v1", "fx-v1"));
        Map<String, String> ghost = callOn(as(MYSQL.getUsername(), MYSQL.getPassword()),
                "ops_lock_execution_auth", "98765432", "1", "1", "1", "0");
        shippedMissingExecAuthCode = ghost.get("auth_code");
        shippedMissingExecAuthOk = ghost.get("auth_ok");
        shippedMissingExecFrozenPlan = ghost.get("frozen_plan_id");
        System.out.println("[交付态读数] 容器库默认=" + shippedDbDefaultCollation
                + " 例程 collation_connection=" + shippedRoutineCollation
                + " 形参 collation=" + shippedParamCollation
                + " 字符接口枚数=" + shippedStringInterfaceCount
                + " 与 ops 列不一致的接口枚数=" + shippedCollationMismatchCount
                + " ops 列 collation 集合=" + shippedOpsColumnCollations
                + " 列 collation=" + shippedColumnCollation
                + " append=" + trim(shippedAppendError, 170)
                + " append(root)=" + trim(shippedAppendErrorAsRoot, 170)
                + " op5=" + trim(shippedOpFiveError, 170)
                + " 不存在的 execution => auth_code=" + shippedMissingExecAuthCode
                + "/auth_ok=" + shippedMissingExecAuthOk + "/frozen_plan_id=" + shippedMissingExecFrozenPlan);
    }

    /** 定义者对 run 持有的列级 UPDATE 授权覆盖的列名清单（列级授权生效的证据；PRIVILEGE_TYPE 本身不含列名）。 */
    private static String definerUpdateGrantsOnRun() {
        // information_schema 的 GRANTEE 带单引号（形如 'x'@'%'），拿裸名比较永远零行；这里用 CHAR(39) 剥引号再比
        return scalar("SELECT COALESCE(GROUP_CONCAT(COLUMN_NAME ORDER BY COLUMN_NAME), '')"
                + " FROM information_schema.COLUMN_PRIVILEGES"
                + " WHERE REPLACE(GRANTEE, CHAR(39), '') = 'ops_definer@%'"
                + " AND TABLE_SCHEMA='mall' AND TABLE_NAME='ops_diagnosis_run'"
                + " AND PRIVILEGE_TYPE='Update'");
    }

    /** 四枚口令只在第一次灌脚本时生成；重灌沿用同一组（脚本是 {@code CREATE USER IF NOT EXISTS}，第二趟不会重置口令）。 */
    private static void applyUserScriptWithFreshPasswords() throws SQLException, java.io.IOException {
        if (readerPwd == null) {
            readerPwd = randomSecret();
            writerPwd = randomSecret();
            writerAdminPwd = randomSecret();
            definerPwd = randomSecret();
        }
        String script = MallMysqlContainer.readSql(USER_SCRIPT);

        // 替换点按变量名逐条定位并断言恰好一处；不能数占位符总个数（脚本里该字面共 9 处：4 处 SET + 4 处右值 + 1 处注释）
        String injected = script;
        String[][] points = {
                {"@ops_reader_pwd", readerPwd},
                {"@ops_writer_pwd", writerPwd},
                {"@ops_writer_admin_pwd", writerAdminPwd},
                {"@ops_definer_pwd", definerPwd},
        };
        for (String[] pt : points) {
            String pat = "(?m)^SET\\s+" + pt[0] + "\\s*=\\s*'"
                    + Pattern.quote(PWD_PLACEHOLDER.substring(1, PWD_PLACEHOLDER.length() - 1)) + "'";
            assertThat(countMatches(Pattern.compile(pat), injected))
                    .as("%s 的 SET 替换点行数", pt[0]).isEqualTo(1);
            injected = injected.replaceFirst(pat,
                    "SET " + pt[0] + " = '" + java.util.regex.Matcher.quoteReplacement(pt[1]) + "'");
        }
        Pattern leftover = Pattern.compile("(?m)^SET\\s+@ops_\\w+_pwd\\s*=\\s*"
                + Pattern.quote(PWD_PLACEHOLDER));
        assertThat(leftover.matcher(injected).find())
                .as("四处 SET 都换完后不该再有未替换的 SET 行").isFalse();

        assertThat(rootPw).as("前置：建库步骤已用 root 连上（CLI 投递复用同一条口令）").isNotNull();
        ProcessBuilder pb = new ProcessBuilder("docker", "exec", "-i", "-e", "MYSQL_PWD=" + rootPw,
                MYSQL.getContainerId(), "mysql", "-uroot", "--default-character-set=utf8mb4", "--database=mall");
        pb.redirectErrorStream(false);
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
        assertThat(out).as("§4/§5 任一总结闸没过 ⇒ 判「权限迁移未成功」").doesNotContain("FAIL");
        assertThat(out).contains("PASS 可以继续 §5");
        assertThat(out).contains("PASS 先撤后授");
        assertThat(out).contains("PASS 对照表全过");
        // 前置校验：十枚对象必须真在容器里建起来（缺任一枚，后面每条断言都会红在别处，读不出过程行为）
        // 计数沿革：6+1 → 7+1（MO-D104-5 ops_request_cancel）→ 10+1（2026-10-26 补登记
        // ops_run_append_evidence / ops_run_draft_plan / ops_detect_upsert_incident，见 原数据库设计 03 §5.1）
        assertThat(scalarLong("SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall'"))
                .as("容器内例程总数（10 过程 + 1 函数；§0/§4 的临时对象此时应已 DROP）").isEqualTo(11);
    }

    // ------------------------------------------------------------------
    // 工装：CALL / 种子 / 回读
    // ------------------------------------------------------------------

    /**
     * 建一行 run。两段账号：incident 走 {@code ops_writer}（G-24 有 incident 的列级 INSERT）；
     * run 走 {@code ops_writer_admin} —— 2026-10-26 起 L0a 的领取路径要求 {@code queue_deadline_at}
     * 非空且未过期（{@code QUEUE_DEADLINE_MISSING}），而该列只在 G-85 的列级 INSERT 清单里，
     * {@code ops_writer} 的 G-24 不含它 ⇒ 夹具必须按真实建 run 的账号来种，⛔ 不能给 ops_writer 补权。
     */
    private static long newRun() {
        int s = SEED.incrementAndGet();
        long incidentId;
        try (Connection c = as("ops_writer", writerPwd); Statement st = c.createStatement()) {
            st.executeUpdate("INSERT INTO mall.ops_incident(incident_no,fingerprint,type,title,detected_at)"
                    + " VALUES('INC-20261015-R" + s + "','fp-r-" + s + "','PAY_ORDER_MISMATCH','t',NOW())",
                    Statement.RETURN_GENERATED_KEYS);
            try (ResultSet rs = st.getGeneratedKeys()) {
                rs.next();
                incidentId = rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("ops_writer 建 incident 失败（列级 INSERT 清单漂了？）：" + e.getMessage(), e);
        }
        try (Connection c = as("ops_writer_admin", writerAdminPwd); Statement st = c.createStatement()) {
            st.executeUpdate("INSERT INTO mall.ops_diagnosis_run(incident_id,queue_deadline_at)"
                    + " VALUES(" + incidentId + ", DATE_ADD(NOW(), INTERVAL 120 SECOND))",
                    Statement.RETURN_GENERATED_KEYS);
            try (ResultSet rs = st.getGeneratedKeys()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("ops_writer_admin 建 run 失败（G-85 列级 INSERT 清单漂了？）：" + e.getMessage(), e);
        }
    }

    /**
     * 计划草案的唯一入口现在是受控过程 {@code ops_run_draft_plan}：`ops_repair_plan` 的 INSERT 只授
     * {@code ops_definer}（G-102），`ops_writer` 直插自 2026-10 起报 1142 ⇒ 种子必须走过程。
     * 过程要求 run 处于 RUNNING(2) 且 owner/租约/fence 三件套齐 ⇒ 先建 run 再 op=1 领取。
     * 产出的语义与旧直插一致（{@code created_by='agent'}、version=该 incident 的第一版、status=PLAN_READY）。
     */
    private static long newPlan(String actionLit, String paramsLit, String precondLit) {
        long run = newRun();
        Map<String, String> r;
        try {
            assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code"))
                    .as("newPlan 前置：claim 必须成功（否则草稿过程只会回 LEASE_NOT_HELD）").isEqualTo("CLAIMED");
            try (Connection c = as("ops_writer", writerPwd)) {
                r = callOn(c, "ops_run_draft_plan", q1(run), q("worker-A"), "1",
                        actionLit, precondLit, paramsLit, "2", q("L1"), q("seed"));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("经 ops_run_draft_plan 造草稿失败：" + e.getMessage(), e);
        }
        assertThat(r.get("result_code")).as("经过程造草稿：%s", actionLit).isEqualTo("DRAFTED");
        return Long.parseLong(r.get("plan_id"));
    }

    /** 执行记录走 ops_writer_admin 的列级 INSERT 清单（status/fence 只能取 DDL 默认 1/0）。 */
    private static long newExecution(long planId, long orderId) {
        String sql = "INSERT INTO mall.ops_repair_execution(plan_id,plan_version,order_id,action,params_digest,"
                + "params_snapshot,preconditions_snapshot,idempotency_key,precheck_result)"
                + " VALUES(" + planId + ",1," + orderId + ",'reconcile_order_payment',REPEAT('a',64),"
                + "'{\"order_id\":" + orderId + "}','{\"paid\":true}',"
                + "'" + planId + ":reconcile_order_payment:1','{\"all\":true}')";
        try (Connection c = as("ops_writer_admin", writerAdminPwd); Statement st = c.createStatement()) {
            st.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
            try (ResultSet rs = st.getGeneratedKeys()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("ops_writer_admin 建执行记录失败：" + e.getMessage(), e);
        }
    }

    /** 把计划推到 AWAITING_APPROVAL（1→2→3），返回过程码序列；资格位只在 2→3 那一步由过程发。 */
    private static void pushPlanToAwaitingApproval(long planId) throws SQLException {
        Map<String, String> a = transition(planId, 1, 2, "human:ops", "precheck");
        assertThat(a.get("result_code")).as("1→2 合法边").isEqualTo("TRANSITIONED");
        Map<String, String> b = transition(planId, 2, 3, "human:ops", "submit");
        assertThat(b.get("result_code")).as("2→3 合法边（发资格位）").isEqualTo("TRANSITIONED");
        assertThat(b.get("approval_eligible")).as("2→3 之后资格位=1").isEqualTo("1");
    }

    private static Map<String, String> lifecycle(long runId, int op, String owner, int leaseSeconds,
                                                 int expectFence) throws SQLException {
        return lifecycle(runId, op, owner, leaseSeconds, expectFence, null, null);
    }

    private static Map<String, String> lifecycle(long runId, int op, String owner, int leaseSeconds,
                                                 int expectFence, Integer finalStatus, String snapshotLit)
            throws SQLException {
        try (Connection c = as("ops_writer", writerPwd)) {
            return call(c, "ops_run_lifecycle", lc(runId, op, owner, leaseSeconds, expectFence,
                    finalStatus, snapshotLit));
        }
    }

    private static Map<String, String> append(long runId, String owner, int fence, String eventType,
                                              String payloadLit) throws SQLException {
        try (Connection c = as("ops_writer", writerPwd)) {
            return call(c, "ops_event_append", q1(runId), q(owner), q1(fence), q(eventType),
                    q("agent-diagnoser"), "NULL", payloadLit);
        }
    }

    private static Map<String, String> budget(long runId, int fence, int op, String reservationLit,
                                              String amountLit, String priceVer, String fxVer) throws SQLException {
        try (Connection c = as("ops_writer", writerPwd)) {
            return call(c, "ops_budget_apply", ba(runId, fence, op, reservationLit, amountLit, priceVer, fxVer));
        }
    }

    private static Map<String, String> transition(long planId, int from, int to, String actor, String reason)
            throws SQLException {
        try (Connection c = as("ops_writer_admin", writerAdminPwd)) {
            return call(c, "ops_plan_transition", q1(planId), String.valueOf(from), String.valueOf(to),
                    q(actor), q(reason));
        }
    }

    private static Map<String, String> approve(long planId, int version, String approver) throws SQLException {
        try (Connection c = as("ops_writer_admin", writerAdminPwd)) {
            return call(c, "ops_approve_plan", q1(planId), String.valueOf(version), q(approver), "1");
        }
    }

    /** 真实 SQL 字面量拼装（十进制标度要逐字节可控，入参一律收 SQL 字面量，不让驱动去猜类型）。 */
    private static Map<String, String> call(Connection c, String routine, String... literalArgs)
            throws SQLException {
        String sql = "CALL mall." + routine + "(" + String.join(",", literalArgs) + ")";
        try (Statement s = c.createStatement()) {
            boolean hasRs = s.execute(sql);
            assertThat(hasRs).as("%s 必须返回结果集（形制：每枚过程只返回一枚结果集，⛔ 用 OUT 复制状态）", routine).isTrue();
            Map<String, String> out = new LinkedHashMap<>();
            try (ResultSet rs = s.getResultSet()) {
                ResultSetMetaData md = rs.getMetaData();
                int n = md.getColumnCount();
                assertThat(rs.next()).as("%s 结果集恰好一行", routine).isTrue();
                for (int i = 1; i <= n; i++) {
                    out.put(md.getColumnLabel(i), rs.getString(i));
                }
                assertThat(rs.next()).as("%s 结果集只有一行", routine).isFalse();
            }
            while (s.getMoreResults() || s.getUpdateCount() != -1) {
                // CALL 之后不该有第二个结果集：排空并把「有第二枚」这件事交回调用方（这里刻意不吞异常）
            }
            return out;
        }
    }

    /** 同一枚调用但走指定连接（事务边界与并发用例使用）。 */
    private static Map<String, String> callOn(Connection c, String routine, String... literalArgs)
            throws SQLException {
        return call(c, routine, literalArgs);
    }

    private static String q0(String raw) {
        return "'" + raw + "'";
    }

    private static String q(String raw) {
        return "'" + raw.replace("'", "''") + "'";
    }

    private static String q1(Object v) {
        return String.valueOf(v);
    }

    private static int countMatches(Pattern p, String text) {
        int n = 0;
        java.util.regex.Matcher m = p.matcher(text);
        while (m.find()) {
            n++;
        }
        return n;
    }

    private static long scalarLong(String sql) {
        String v = scalar(sql);
        assertThat(v).as("回读必须有行：%s", trim(sql, 120)).isNotNull();
        return Long.parseLong(v);
    }

    private static String scalar(String sql) {
        try (Connection c = root(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) {
            throw new IllegalStateException("回读失败：" + e.getMessage() + " / " + trim(sql, 160), e);
        }
    }

    /** run 的可观测状态指纹：终态列 + 生命周期列 + 账务四列 + 序号水位（十进制标度原样进串，可做逐字节不变的比对）。 */
    private static String runState(long runId) {
        return scalar("SELECT CONCAT_WS('#',`status`,IFNULL(`worker_owner`,'N'),"
                + "IFNULL(`lease_until`,'N'),`fence`,`last_event_seq`,`budget_limit`,`budget_reserved`,"
                + "`budget_settled`,`budget_overrun`,IFNULL(`finished_at`,'N'),"
                + "IFNULL(`heartbeat_at`,'N')) FROM mall.ops_diagnosis_run WHERE id=" + runId);
    }

    private static String runCol(long runId, String colExpr, String alias) {
        String v = scalar("SELECT " + colExpr + " AS " + alias + " FROM mall.ops_diagnosis_run WHERE id=" + runId);
        assertThat(v).as("%s（run %s 必须在库里）", alias, runId).isNotNull();
        return v;
    }

    private static String planCol(long planId, String expr) {
        return scalar("SELECT " + expr + " FROM mall.ops_repair_plan WHERE id=" + planId);
    }

    /** 事件流指纹：条数 + 逐条 (seq,event_type,class) ⇒ 「序号与事件同事务」「终态事件不缺」的观测面。 */
    private static String eventState(long runId) {
        String v = scalar("SELECT CONCAT(COUNT(*),'|',COALESCE(GROUP_CONCAT(CONCAT(seq,':',event_type,':',event_class)"
                + " ORDER BY seq),'')) FROM mall.ops_diagnosis_event WHERE run_id=" + runId);
        return v == null ? "0|" : v;
    }

    private static long auditCount(String key) {
        return scalarLong("SELECT COUNT(*) FROM mall.ops_audit_event WHERE event_key=" + q(key));
    }

    /** 整行指纹：逐列 name=value 拼接（NULL 显式标出）。验证「任何列都没改」必须整行比，不能只比一列。 */
    private static String rowFingerprint(String table, long id) {
        try (Connection c = root(); PreparedStatement ps = c.prepareStatement(
                "SELECT * FROM mall." + table + " WHERE id=?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return "<NO-ROW>";
                }
                ResultSetMetaData md = rs.getMetaData();
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    sb.append(md.getColumnName(i)).append('=').append(rs.getString(i)).append(';');
                }
                return sb.toString();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("整行指纹读取失败 " + table + "#" + id + "：" + e.getMessage(), e);
        }
    }

    private static long tableCount(String like) {
        return scalarLong("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='mall'"
                + " AND TABLE_NAME LIKE '" + like + "'");
    }

    private static long tableCount(Statement s, String like) throws SQLException {
        try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM information_schema.TABLES"
                + " WHERE TABLE_SCHEMA='mall' AND TABLE_NAME LIKE '" + like + "'")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** 「未越表」的观测面：业务表只数条数与最大主键（新写必然推动其中之一）。 */
    private static String businessFingerprint() {
        return scalar("SELECT CONCAT_WS('#',"
                + "(SELECT COUNT(*) FROM mall.oms_order),(SELECT COALESCE(MAX(id),0) FROM mall.oms_order),"
                + "(SELECT COUNT(*) FROM mall.oms_order_item),(SELECT COALESCE(MAX(id),0) FROM mall.oms_order_item),"
                + "(SELECT COUNT(*) FROM mall.oms_order_operate_history),"
                + "(SELECT COALESCE(MAX(id),0) FROM mall.oms_order_operate_history),"
                + "(SELECT COUNT(*) FROM mall.ums_member),"
                + "(SELECT COUNT(*) FROM mall.pms_sku_stock),(SELECT COALESCE(SUM(lock_stock),0) FROM mall.pms_sku_stock))");
    }

    private static String digestOf(long planId) {
        return scalar("SELECT mall." + FUNC + "(" + planId + ", 1)");
    }

    private static String randomSecret() {
        byte[] buf = new byte[24];
        new java.security.SecureRandom().nextBytes(buf);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    private static String trim(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.substring(0, Math.min(s.length(), max));
    }
    // ------------------------------------------------------------------
    // 例程临时改写工装：只针对本守卫容器内的过程定义（不动真实库、不动脚本文件），
    // 用于验证「摘掉某条守卫后原断言必须失败」
    // ------------------------------------------------------------------

    /** 探针：守卫被摘掉之后应能观测到「坏事做得成」，否则原断言无条件成立、测不出问题。 */
    private interface Probe {
        void run() throws Exception;
    }

    /** 七枚对象的 SHOW CREATE 文本与建它时那一行的会话设置（还原时要照原样把 NAMES/sql_mode 设回去）。 */
    private static final class RoutineDef {
        String text;
        String charset;
        String collation;
        String sqlMode;
    }

    private static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("sha256 不可用：" + e.getMessage(), e);
        }
    }

    private static RoutineDef showCreate(String kind, String name) {
        try (Connection c = root(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SHOW CREATE " + kind + " `" + name + "`")) {
                if (!rs.next()) {
                    throw new IllegalStateException("SHOW CREATE " + kind + " " + name + " 没有行 ⇒ 对象不在容器里");
                }
                ResultSetMetaData md = rs.getMetaData();
                Map<String, String> cols = new LinkedHashMap<>();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    cols.put(md.getColumnLabel(i), rs.getString(i));
                }
                RoutineDef d = new RoutineDef();
                d.text = cols.get("Create " + kind.substring(0, 1)
                        + kind.substring(1).toLowerCase(java.util.Locale.ROOT));
                d.charset = cols.get("character_set_client");
                d.collation = cols.get("collation_connection");
                d.sqlMode = cols.get("sql_mode");
                assertThat(d.text).as("%s 的 SHOW CREATE 文本（读不到就是列名口径漂了：%s）",
                        name, cols.keySet()).isNotNull();
                assertThat(c.getCatalog()).as("DDL 连接的目标库必须是 mall（SHOW CREATE 出来的例程名非限定）")
                        .isEqualTo("mall");
                return d;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SHOW CREATE " + kind + " " + name + " 失败：" + e.getMessage(), e);
        }
    }

    /** 例程授权的真源是 mysql.procs_priv（MySQL 8.0.46 里 information_schema.ROUTINE_PRIVILEGES 不存在）。 */
    private static List<String> granteesOf(String kind, String name) {
        List<String> out = new ArrayList<>();
        try (Connection c = root(); PreparedStatement ps = c.prepareStatement(
                "SELECT CONCAT(User,'@',Host) FROM mysql.procs_priv"
                        + " WHERE Db='mall' AND Routine_name=? AND Routine_type=? ORDER BY 1")) {
            ps.setString(1, name);
            ps.setString(2, kind.toUpperCase(java.util.Locale.ROOT));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("mysql.procs_priv 回读失败：" + e.getMessage(), e);
        }
        return out;
    }

    private static void rootExec(List<String> statements) {
        try (Connection c = root(); Statement s = c.createStatement()) {
            for (String sql : statements) {
                s.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("root 侧工装语句失败：" + trim(e.getMessage(), 240), e);
        }
    }

    /**
     * 按字节还原/替换本容器内的例程定义：把建它那一趟记录的会话设置（{@code SET NAMES} 与 {@code sql_mode}）
     * 原样设回去再 CREATE，最后照 {@code mysql.procs_priv} 补回 EXECUTE。
     * 刻意不提供「覆盖排序规则」的口子：形参排序规则跟的是库默认，拿 {@code SET NAMES} 去覆盖
     * 只会造出「collation_connection 好看、对象照样调不动」的假通过。
     */
    private static void recreate(String kind, String name, RoutineDef def, List<String> grantees) {
        List<String> st = new ArrayList<>();
        st.add("SET NAMES " + def.charset + " COLLATE " + def.collation);
        st.add("SET SESSION sql_mode = '" + def.sqlMode + "'");
        st.add("DROP " + kind + " IF EXISTS mall." + name);
        st.add(def.text);
        for (String g : grantees) {
            st.add("GRANT EXECUTE ON " + kind + " mall." + name + " TO " + quoteGrantee(g));
        }
        rootExec(st);
    }

    private static String quoteGrantee(String userAtHost) {
        int at = userAtHost.lastIndexOf('@');
        return "'" + userAtHost.substring(0, at) + "'@'" + userAtHost.substring(at + 1) + "'";
    }

    /**
     * 临时替换并按字节还原：取回定义 → 逐条替换（每条必须先命中且只命中一次）
     * → DROP + CREATE 削弱版 → 补回 EXECUTE → 跑探针 → finally 还原原定义与原授权 → 回读 sha256 必须等于起点。
     *
     * <p>「替换是否真的落地」必须当场断言：字符串没命中时 {@code replace()} 静默返回原文，
     * 削弱等于没削弱，探针无论通过还是失败都读不出问题，是最具迷惑性的假通过。
     */
    private static void mutateAndRestore(String kind, String name, List<String[]> edits, Probe probe)
            throws Exception {
        RoutineDef orig = showCreate(kind, name);
        String sha0 = sha256(orig.text);
        List<String> grantees = granteesOf(kind, name);
        assertThat(grantees).as("前置：%s 至少授过定义者与运行账号（DROP 会连带授权一起消失）", name).isNotEmpty();
        RoutineDef weak = new RoutineDef();
        weak.text = orig.text;
        weak.charset = orig.charset;
        weak.collation = orig.collation;
        weak.sqlMode = orig.sqlMode;
        for (String[] e : edits) {
            int hits = countMatches(Pattern.compile(Pattern.quote(e[0])), weak.text);
            assertThat(hits).as("变异锚点在 %s 定义里必须恰好命中一次（命中 0 次＝锚点漂了＝假变异）：<<%s>>",
                    name, e[0]).isEqualTo(1);
            weak.text = weak.text.replace(e[0], e[1]);
            // 「替换有没有真落地」的正确验证 = 替换文本恰好出现一次；「锚点归零」不是有效验证：
            // 有的替换文本是「锚点 + 追加一段」，锚点天然还在，按锚点归零会把成功的替换误读成失败。
            assertThat(countMatches(Pattern.compile(Pattern.quote(e[1])), weak.text))
                    .as("变异版必须带上替换文本（带不上＝replace 静默没命中＝假变异）：%s", name).isEqualTo(1);
        }
        assertThat(weak.text).as("削弱版必须与原定义不同字节").isNotEqualTo(orig.text);
        try {
            recreate(kind, name, weak, grantees);
            assertThat(sha256(showCreate(kind, name).text))
                    .as("变异版确实装上了（回读 sha256 == 削弱版）").isEqualTo(sha256(weak.text));
            probe.run();
        } finally {
            recreate(kind, name, orig, grantees);
            assertThat(sha256(showCreate(kind, name).text))
                    .as("%s 还原后必须按字节等于起点", name).isEqualTo(sha0);
            assertThat(granteesOf(kind, name)).as("%s 的 EXECUTE 授权照原样补回", name).isEqualTo(grantees);
        }
    }

    /** Matcher 在本 Java 版本没有 findAll()，自己收集一遍；结果直接用作「体内事务控制语句枚数」。 */
    private static List<String> reHits(Pattern p, String text) {
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = p.matcher(text);
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }

    /** 剥掉例程体里的注释（本容器灌脚本时客户端已剥行注释，这里再剥一次是纵深）；事务控制语句只在剥完之后统计。 */
    private static String stripComments(String def) {
        String s = def.replaceAll("(?s)/\\*.*?\\*/", " ");
        s = s.replaceAll("(?m)--[^\\n]*", " ");
        s = s.replaceAll("(?m)#.*$", " ");
        return s;
    }

    /** op=1..4 的入参拼装（p_lease_seconds 在**分支之前**就被校验 ⇒ 每路都要给 1~3600 的合法值）。 */
    private static String[] lc(long runId, int op, String owner, int leaseSeconds, int expectFence,
                               Integer finalStatus, String snapshotLit) {
        return new String[]{q1(runId), String.valueOf(op), q(owner), String.valueOf(leaseSeconds),
                q1(expectFence), finalStatus == null ? "NULL" : String.valueOf(finalStatus),
                snapshotLit == null ? "NULL" : snapshotLit};
    }

    private static String[] ba(long runId, int fence, int op, String reservationLit, String amountLit,
                               String priceVer, String fxVer) {
        return new String[]{q1(runId), q1(fence), String.valueOf(op), reservationLit, amountLit,
                nq(priceVer), nq(fxVer)};
    }

    /** null 转 SQL NULL，非 null 转引号字面量（不允许用字符串 "null" 冒充 SQL NULL）。 */
    private static String nq(String v) {
        return v == null ? "NULL" : q(v);
    }

    /** root 在守卫容器里跑一条 SQL，返回 "错误码:消息"；跑通返回 null（负向断言应搭配一条同形状的正向断言，避免「恒拒」测不出问题）。 */
    private static String errorOfRoot(String sql) {
        try (Connection c = root(); Statement s = c.createStatement()) {
            s.execute(sql);
            return null;
        } catch (SQLException e) {
            return e.getErrorCode() + "/" + e.getSQLState() + ":" + trim(e.getMessage(), 300);
        }
    }

    // ------------------------------------------------------------------
    // A 族：ops_run_lifecycle 四路（领取 / 续租 / 夺权 / 结束）
    // ------------------------------------------------------------------

    @Test
    void claimOfSameRunLetsExactlyOneWorkerThrough() throws Exception {
        long run = newRun();
        assertThat(runState(run)).as("起点：QUEUED(1)、无持有者、无租约、fence=0")
                .startsWith("1#N#N#0#0#2.0000#0.0000#0.0000#0#N");

        Map<String, String> a;
        final Map<String, String> b = new LinkedHashMap<>();
        final AtomicReference<Throwable> bErr = new AtomicReference<>();
        final AtomicReference<Long> bElapsed = new AtomicReference<>(0L);
        try (Connection ca = as("ops_writer", writerPwd)) {
            ca.setAutoCommit(false);
            // 不再显式 `SELECT … FOR UPDATE`：ops_writer 没有「带锁定子句的 SELECT」（M1 权限定界），
            // 过程内部本来就会锁 run 行并持有到调用方提交 ⇒ 锁语义由过程承担，判据不变。
            a = callOn(ca, "ops_run_lifecycle", lc(run, 1, "worker-A", 600, 0, null, null));
            assertThat(a.get("result_code")).as("A 领到").isEqualTo("CLAIMED");
            assertThat(a.get("affected_rows")).isEqualTo("1");
            assertThat(a.get("new_fence")).as("fence 由过程递增、⛔ 不由调用方自报").isEqualTo("1");

            Thread tb = new Thread(() -> {
                long t0 = System.currentTimeMillis();
                try (Connection cb = as("ops_writer", writerPwd)) {
                    cb.setAutoCommit(false);
                    b.putAll(callOn(cb, "ops_run_lifecycle", lc(run, 1, "worker-B", 600, 0, null, null)));
                    cb.commit();
                } catch (Throwable e) {
                    bErr.set(e);
                }
                bElapsed.set(System.currentTimeMillis() - t0);
            }, "second-claimer");
            tb.setDaemon(true);
            tb.start();
            Thread.sleep(1500);
            // A 还没提交：另一连接（MVCC 快照读）此刻读到的仍是 fence=0；「只有一个领到」的库侧读数在提交之后取
            assertThat(runCol(run, "`fence`", "f")).as("A 未提交 ⇒ 别的连接读不到它那 +1（未提交的写不可见）")
                    .isEqualTo("0");
            ca.commit();
            tb.join(90_000);
        }
        assertThat(bErr.get()).as("第二路 worker 不该报错，而是拿 0 行").isNull();
        assertThat(b).as("第二路必须有一行结果").isNotEmpty();
        assertThat(b.get("affected_rows")).as("并发两路只有一个领到 ⇒ 另一个 0 行").isEqualTo("0");
        assertThat(b.get("result_code")).as("未领到的那一读到的码（返回实际状态供收敛）")
                .isIn("NOT_CLAIMABLE", "ALREADY_CLAIMED");
        assertThat(b.get("actual_owner")).as("B 在锁上等到 A 提交后读到的实际持有者").isEqualTo("worker-A");
        assertThat(bElapsed.get()).as("B 必须真等过 A 的提交（没等=没锁=判据恒真）")
                .isGreaterThan(900L);
        assertThat(runState(run)).as("库侧读数：只有一个持有者、fence 只 +1、状态 RUNNING(2)")
                .startsWith("2#worker-A#").contains("#1#0#2.0000#0.0000#0.0000#0#N");
        assertThat(scalarLong("SELECT COUNT(*) FROM mall.ops_diagnosis_run WHERE id=" + run)).isEqualTo(1);
    }

    @Test
    void renewAndFinishRefuseAnUnclaimedRun() throws Exception {
        long run = newRun();
        String before = runState(run);
        Map<String, String> r2 = lifecycle(run, 2, "worker-X", 600, 0);
        assertThat(r2.get("result_code")).as("没人领取过 ⇒ 续租 0 行").isEqualTo("LEASE_NOT_HELD");
        assertThat(r2.get("affected_rows")).isEqualTo("0");
        Map<String, String> r4 = lifecycle(run, 4, "worker-X", 600, 0, 3,
                "'{\"agents\":[],\"messages\":[],\"step_trace\":[]}'");
        assertThat(r4.get("result_code")).as("未领取就收口 ⇒ 0 行").isEqualTo("LEASE_NOT_HELD");
        assertThat(r4.get("affected_rows")).isEqualTo("0");
        assertThat(runState(run)).as("两发被拒之后 run 一个字节没动").isEqualTo(before);
        assertThat(eventState(run)).as("被拒的收口没留终态事件").isEqualTo("0|");

        // 正向对照：同一枚 run 领取之后，同两条调用都必须成功（否则上面的「0 行」是无条件成立的空断言）
        assertThat(lifecycle(run, 1, "worker-X", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(lifecycle(run, 2, "worker-X", 900, 1, null, null).get("affected_rows"))
                .as("阳性对照：领取后续租拿得到 1 行").isEqualTo("1");
        assertThat(lifecycle(run, 4, "worker-X", 600, 1, 3,
                "'{\"agents\":[],\"messages\":[],\"step_trace\":[]}'").get("affected_rows"))
                .as("阳性对照：领取后收口拿得到 1 行").isEqualTo("1");
    }

    @Test
    void renewMovesLeaseButNeitherFenceNorStatus() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 60, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String fenceBefore = runCol(run, "`fence`", "f");
        String statusBefore = runCol(run, "`status`", "s");
        String leaseBefore = runCol(run, "IFNULL(`lease_until`,'N')", "l");

        Map<String, String> r = lifecycle(run, 2, "worker-A", 900, Integer.parseInt(fenceBefore), null, null);
        assertThat(r.get("result_code")).isEqualTo("RENEWED");
        assertThat(r.get("affected_rows")).isEqualTo("1");
        assertThat(r.get("new_fence")).as("续租路的过程返回里不该有新 fence（fence 递增只发生在领取/夺权）").isNull();
        assertThat(runCol(run, "`fence`", "f")).as("🔴 续租 ⇒ fence 不变（卡 ⑩（2））").isEqualTo(fenceBefore);
        assertThat(runCol(run, "`status`", "s")).as("🔴 续租 ⇒ 不改 status").isEqualTo(statusBefore);
        String leaseAfter = runCol(run, "IFNULL(`lease_until`,'N')", "l");
        assertThat(leaseAfter.compareTo(leaseBefore)).as("租约前移：%s → %s", leaseBefore, leaseAfter)
                .isPositive();
        // 三件套里 fence 报错 ⇒ 续租拒（这是「不变」的反面证据：租约认的是当前 fence）
        assertThat(lifecycle(run, 2, "worker-A", 900, Integer.parseInt(fenceBefore) + 5, null, null)
                .get("result_code")).as("fence 不符的续租 ⇒ 拒").isEqualTo("LEASE_NOT_HELD");
    }

    @Test
    void takeoverOnlyAfterLeaseExpiryAndBumpsFenceByOne() throws Exception {
        // 「未过期被拒」与「过期可夺」分用两枚 run：拿同一枚 1 秒租约去测「未过期」等于和调度/停顿抢时间，容易读出偶发失败
        long held = newRun();
        assertThat(lifecycle(held, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String heldFence = runCol(held, "`fence`", "f");
        Map<String, String> early = lifecycle(held, 3, "worker-B", 600, Integer.parseInt(heldFence), null, null);
        assertThat(early.get("result_code")).as("租约未过期 ⇒ 无夺权资格").isEqualTo("TAKEOVER_REFUSED");
        assertThat(early.get("affected_rows")).isEqualTo("0");
        assertThat(runCol(held, "`fence`", "f")).as("被拒的夺权不动 fence").isEqualTo(heldFence);

        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 1, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String fenceBefore = runCol(run, "`fence`", "f");
        Thread.sleep(2000);
        Map<String, String> t = lifecycle(run, 3, "worker-B", 600, Integer.parseInt(fenceBefore), null, null);
        assertThat(t.get("result_code")).as("lease_until<NOW() ⇒ 允许夺权").isEqualTo("TAKEN_OVER");
        assertThat(t.get("affected_rows")).isEqualTo("1");
        assertThat(t.get("new_fence")).as("夺权 ⇒ fence+1").isEqualTo(String.valueOf(Integer.parseInt(fenceBefore) + 1));
        assertThat(runState(run)).as("持有者换成 B、fence 只 +1").startsWith("2#worker-B#")
                .contains("#" + (Integer.parseInt(fenceBefore) + 1) + "#");
        assertThat(auditCount("run:" + run + ":takeover:" + (Integer.parseInt(fenceBefore) + 1)))
                .as("夺权是同事务审计（唯一授权撤销点=本事务提交新 fence）").isEqualTo(1);

        // 失权旧 worker：三件套里的 fence 已经过期，renew/finish/append 一律 0 行
        assertThat(lifecycle(run, 2, "worker-A", 600, Integer.parseInt(fenceBefore), null, null)
                .get("result_code")).as("旧 owner 拿旧 fence 续租 ⇒ 拒").isEqualTo("LEASE_NOT_HELD");
        assertThat(lifecycle(run, 4, "worker-A", 600, Integer.parseInt(fenceBefore), 3, null)
                .get("affected_rows")).as("旧 owner 收口 ⇒ 0 行").isEqualTo("0");
        assertThat(append(run, "worker-A", Integer.parseInt(fenceBefore), "agent.message", "'{}'")
                .get("affected_rows")).as("旧 owner 写事件 ⇒ 0 行").isEqualTo("0");
        // 持有者自己夺权 ⇒ 拒（走续租）
        assertThat(lifecycle(run, 3, "worker-B", 600, Integer.parseInt(fenceBefore) + 1, null, null)
                .get("result_code")).as("持有者不需要夺权").isEqualTo("TAKEOVER_REFUSED");
    }

    @Test
    void finishCommitsSnapshotStatusAndTerminalEventAtomically() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(eventState(run)).as("起点没有事件").isEqualTo("0|");
        String snap = "'{\"agents\":[{\"role\":\"diagnoser\"}],\"messages\":[{\"kind\":\"result\"}],"
                + "\"step_trace\":[{\"node\":\"collect\"}]}'";
        Map<String, String> f = lifecycle(run, 4, "worker-A", 600, 1, 3, snap);
        assertThat(f.get("result_code")).isEqualTo("FINISHED");
        assertThat(f.get("affected_rows")).isEqualTo("1");
        assertThat(f.get("event_rows")).as("终态事件同事务").isEqualTo("1");
        assertThat(f.get("event_seq")).as("终态事件序号由本过程在同一事务里分配").isEqualTo("1");
        assertThat(runState(run)).as("终态 status=3 + finished_at + 水位=1 一次原子提交")
                .startsWith("3#worker-A#").contains("#1#2.0000#0.0000#0.0000#0#2");
        assertThat(eventState(run)).isEqualTo("1|1:run_completed:1");
        assertThat(runCol(run, "IFNULL(`agents`,'N')", "a"))
                .as("终态快照三列落库（agents）").contains("diagnoser");
        assertThat(runCol(run, "IFNULL(`step_trace`,'N')", "t")).contains("collect");
        assertThat(runCol(run, "IFNULL(`messages`,'N')", "m")).contains("result");
    }

    @Test
    void finishRejectsIllegalEdgesAndCannotOverwriteTerminalState() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String before = runState(run);

        Map<String, String> bad = lifecycle(run, 4, "worker-A", 600, 1, 7, "'{}'");
        assertThat(bad.get("result_code")).as("2→7 不在 §4.3 的边集内").isEqualTo("ILLEGAL_EDGE");
        assertThat(bad.get("affected_rows")).isEqualTo("0");
        assertThat(bad.get("actual_status")).as("非法边要返回实际状态供收敛").isEqualTo("2");
        assertThat(runState(run)).as("非法到态被拒 ⇒ 一个字节没动").isEqualTo(before);
        assertThat(eventState(run)).as("被拒的收口不留事件").isEqualTo("0|");

        assertThat(lifecycle(run, 4, "worker-A", 600, 1, 6, "'{\"agents\":[],\"messages\":[],\"step_trace\":[]}'")
                .get("result_code")).as("2→6 CANCELLING 是合法边").isEqualTo("FINISHED");
        assertThat(runCol(run, "IFNULL(`finished_at`,'N')", "f")).as("6 非终态 ⇒ finished_at 不写").isEqualTo("N");
        assertThat(eventState(run)).isEqualTo("1|1:run_cancelling:1");
        assertThat(lifecycle(run, 4, "worker-A", 600, 1, 7, "'{\"agents\":[],\"messages\":[],\"step_trace\":[]}'")
                .get("result_code")).as("6→7 合法").isEqualTo("FINISHED");
        assertThat(runCol(run, "IFNULL(`finished_at`,'N')", "f")).as("7 CANCELLED ⇒ finished_at 写").isNotEqualTo("N");
        assertThat(eventState(run)).isEqualTo("2|1:run_cancelling:1,2:run_cancelled:1");

        // 终态不可覆盖：同 fence 重放 finish，第二条 0 行（这里从 7 再打 3/4 都是表外边）
        String terminal = runState(run);
        for (int fs : new int[]{3, 4, 7}) {
            Map<String, String> replay = lifecycle(run, 4, "worker-A", 600, 1, fs, null);
            assertThat(replay.get("affected_rows")).as("终态后重放 op=4（到态=%s）⇒ 0 行", fs).isEqualTo("0");
            assertThat(replay.get("result_code")).as("到态=%s 的拒因", fs).isEqualTo("ILLEGAL_EDGE");
        }
        assertThat(runState(run)).as("三发重放之后终态逐字节不变").isEqualTo(terminal);
        assertThat(eventState(run)).as("重放不追加事件").isEqualTo("2|1:run_cancelling:1,2:run_cancelled:1");

        // 未领取过的 run 想直接 1→3：三件套先拒（非法从态的另一发）
        long run2 = newRun();
        assertThat(lifecycle(run2, 4, "worker-A", 600, 0, 3, null).get("result_code"))
                .as("QUEUED 态没有持有者 ⇒ 收口走三件套被拒").isEqualTo("LEASE_NOT_HELD");
        // op 值域
        assertThat(lifecycle(run2, 9, "worker-A", 600, 0, null, null).get("result_code"))
                .as("p_op 只允许 1..4").isEqualTo("PRECONDITION_FAILED");
        assertThat(lifecycle(run2, 1, "", 600, 0, null, null).get("result_code"))
                .as("p_caller_owner 必填（进程身份，⛔ 请求体）").isEqualTo("PRECONDITION_FAILED");
        assertThat(lifecycle(run2, 1, "worker-A", 0, 0, null, null).get("result_code"))
                .as("租约秒数值域 1~3600").isEqualTo("PRECONDITION_FAILED");
    }
    // ------------------------------------------------------------------
    // B 族：ops_event_append 所有权三件套（owner/租约/fence）+ 序号与事件同事务
    // ------------------------------------------------------------------

    @Test
    void appendAdvancesSeqAndWritesEventInOneStep() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(runCol(run, "`last_event_seq`", "s")).isEqualTo("0");

        for (int i = 1; i <= 3; i++) {
            Map<String, String> r = append(run, "worker-A", 1, "agent.message." + i,
                    "'{\"turn\":" + i + "}'");
            assertThat(r.get("result_code")).as("第 %d 发", i).isEqualTo("APPENDED");
            assertThat(r.get("new_seq")).as("返回的 seq 连续").isEqualTo(String.valueOf(i));
            assertThat(r.get("previous_seq")).isEqualTo(String.valueOf(i - 1));
            assertThat(runCol(run, "`last_event_seq`", "s")).as("水位与事件同步").isEqualTo(String.valueOf(i));
        }
        assertThat(eventState(run)).isEqualTo("3|1:agent.message.1:1,2:agent.message.2:1,3:agent.message.3:1");
        assertThat(scalar("SELECT CONCAT(COUNT(*),'|',COALESCE(SUM(event_class=2),0),"
                + "'|',COALESCE(SUM(reservation_id IS NOT NULL),0),'|',"
                + "COALESCE(SUM(price_table_version IS NOT NULL),0),'|',COALESCE(SUM(fx_rate_version IS NOT NULL),0)"
                + ") FROM mall.ops_diagnosis_event WHERE run_id=" + run))
                .as("🔴 本过程⛔ 不写任何账务列（class 恒取默认 1）").isEqualTo("3|0|0|0|0");
    }

    @Test
    void expiredLeaseAppendsNothingAndLeavesSeqUntouched() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 1, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        Thread.sleep(2000);
        String before = runState(run);
        Map<String, String> r = append(run, "worker-A", 1, "agent.message", "'{}'");
        assertThat(r.get("result_code")).as("租约已过 ⇒ 三件套不成立").isEqualTo("LEASE_NOT_HELD");
        assertThat(r.get("affected_rows")).isEqualTo("0");
        assertThat(r.get("new_seq")).as("被拒的发不分配序号").isNull();
        assertThat(runState(run)).as("失权 append 一个字节都不动").isEqualTo(before);
        assertThat(eventState(run)).isEqualTo("0|");
    }

    @Test
    void wrongOwnerWithCorrectFenceAppendsNothing() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String before = runState(run);
        Map<String, String> r = append(run, "worker-EVE", 1, "agent.message", "'{}'");
        assertThat(r.get("result_code")).as("owner 不符 ⇒ 三件套不成立").isEqualTo("LEASE_NOT_HELD");
        assertThat(r.get("affected_rows")).isEqualTo("0");
        assertThat(runState(run)).isEqualTo(before);
        assertThat(eventState(run)).isEqualTo("0|");
        // 正向对照：同一时刻只有真持有者写得进，证明上一条拒绝不是「谁都写不进」的空断言
        assertThat(append(run, "worker-A", 1, "agent.message", "'{}'").get("result_code"))
                .as("真持有者同一条调用必须 APPENDED（否则上一条「0 行」是恒真）").isEqualTo("APPENDED");
    }

    // ------------------------------------------------------------------
    // C 族：ops_budget_apply 五路（预留/结算/释放/待核账/设限）与各边界组合
    // ------------------------------------------------------------------

    @Test
    void reserveRejectsAmountThatWouldBreakTheCeiling() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String before = runState(run);
        Map<String, String> big = budget(run, 1, 1, q("R-" + run + "-1"), "1.5000", "pt-v1", "fx-v1");
        assertThat(big.get("result_code")).isEqualTo("RESERVED");
        assertThat(big.get("budget_reserved")).isEqualTo("1.5000");
        String afterFirst = runState(run);
        assertThat(budget(run, 1, 1, q("R-" + run + "-2"), "0.6000", "pt-v1", "fx-v1").get("result_code"))
                .as("1.5+0.6 > 2.0 ⇒ 上限守卫在发请求前就拒").isEqualTo("OVER_BUDGET_LIMIT");
        assertThat(runState(run)).as("被拒的预留不动聚合值与序号").isEqualTo(afterFirst);
        assertThat(budget(run, 1, 1, q("R-" + run + "-3"), "0.5000", "pt-v1", "fx-v1").get("result_code"))
                .as("阳性对照：恰好补齐到上限（1.5+0.5=2.0 ≤ 2.0）必须过").isEqualTo("RESERVED");
        assertThat(runCol(run, "`budget_reserved`", "r")).isEqualTo("2.0000");
    }

    @Test
    void overSettleIsBookedAndRaisesThePersistentStopFlag() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(budget(run, 1, 1, q("R-" + run + "-1"), "0.3000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RESERVED");
        Map<String, String> s = budget(run, 1, 2, q("R-" + run + "-1"), "2.5000", "pt-v1", "fx-v1");
        assertThat(s.get("result_code")).as("实际账单 2.5 > 预留 0.3 且累计 > 上限 ⇒ ⛔ 不许回滚").isEqualTo("SETTLED");
        assertThat(runCol(run, "`budget_settled`", "v")).as("照实入账").isEqualTo("2.5000");
        assertThat(runCol(run, "`budget_reserved`", "v")).isEqualTo("0.0000");
        assertThat(runCol(run, "`budget_overrun`", "v")).as("同事务置持久停止位").isEqualTo("1");
        assertThat(s.get("event_rows")).as("账务事件同事务").isEqualTo("1");
        assertThat(auditCount("run:" + run + ":BUDGET_STOP"))
                .as("停止位告警审计同事务").isEqualTo(1);
        assertThat(eventState(run)).isEqualTo("2|1:budget_reserved:2,2:budget_settled:2");
        Map<String, String> later = budget(run, 1, 1, q("R-" + run + "-9"), "0.0001", "pt-v1", "fx-v1");
        assertThat(later.get("result_code")).as("此后所有预留一律拒（停止位在库里 ⇒ 重启后仍然拒）")
                .isEqualTo("BUDGET_STOPPED");
        assertThat(runCol(run, "`budget_settled`", "v")).isEqualTo("2.5000");
    }

    @Test
    void duplicateReservationAndSettlementAreRefusedWithoutTouchingAggregates() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(budget(run, 1, 1, q("R-" + run + "-1"), "0.4000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RESERVED");
        String before = runState(run);
        Map<String, String> dup = budget(run, 1, 1, q("R-" + run + "-1"), "0.1000", "pt-v1", "fx-v1");
        assertThat(dup.get("result_code")).as("同预留 + kind=1 二次 ⇒ 过程内先拒").isEqualTo("DUPLICATE_RESERVATION");
        assertThat(runState(run)).as("聚合值逐字节不变").isEqualTo(before);
        assertThat(budget(run, 1, 2, q("R-" + run + "-1"), "0.4000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("SETTLED");
        String settledState = runState(run);
        assertThat(budget(run, 1, 2, q("R-" + run + "-1"), "0.4000", "pt-v1", "fx-v1").get("result_code"))
                .as("同预留二次结算 ⇒ 拒").isEqualTo("ALREADY_SETTLED");
        assertThat(runState(run)).as("二次结算之后聚合值逐字节不变").isEqualTo(settledState);

        // 数据库侧兜底读数：绕开过程直接插同一 (reservation_id, kind) 会报 1062，且 run 三列不变
        String ins = "INSERT INTO mall.ops_diagnosis_event(run_id,seq,event_type,payload,event_class,"
                + "reservation_id,budget_event_kind,price_table_version,fx_rate_version) VALUES("
                + run + ",999,'budget_settled','{}',2,'" + "R-" + run + "-1',2,'pt-v1','fx-v1')";
        String err = errorOfRoot(ins);
        assertThat(err).as("二次结算的唯一键兜底（矩阵行 2「重复调用」）").contains("1062");
        assertThat(runState(run)).as("撞键之后聚合值照旧逐字节不变").isEqualTo(settledState);
    }

    @Test
    void matrixEdgesForReleaseSettlePendingAndCrossRunAreAllRefused() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String rid = "R-" + run + "-";
        assertThat(budget(run, 1, 2, q(rid + "x"), "0.1000", "pt-v1", "fx-v1").get("result_code"))
                .as("矩阵行 2：无预留直接结算 ⇒ 拒").isEqualTo("NO_RESERVATION");
        assertThat(budget(run, 1, 3, q(rid + "x"), "0.1000", "pt-v1", "fx-v1").get("result_code"))
                .as("矩阵行 3：没有 kind=1 就无从释放").isEqualTo("NO_RESERVATION");
        assertThat(budget(run, 1, 4, q(rid + "x"), "0.1000", "pt-v1", "fx-v1").get("result_code"))
                .as("矩阵行 4：必须先有结算事实才允许待核账").isEqualTo("NO_SETTLEMENT_YET");

        assertThat(budget(run, 1, 1, q(rid + "a"), "0.2000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RESERVED");
        assertThat(budget(run, 1, 4, q(rid + "a"), "0.2000", "pt-v1", "fx-v1").get("result_code"))
                .as("已结算但未 ⇒ 待核账仍要 kind=2 在前").isEqualTo("NO_SETTLEMENT_YET");
        assertThat(budget(run, 1, 3, q(rid + "a"), "0.2000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RELEASED");
        assertThat(budget(run, 1, 3, q(rid + "a"), "0.2000", "pt-v1", "fx-v1").get("result_code"))
                .as("矩阵行 3「重复释放」：⛔ 只靠唯一键（同 kind 同预留才是同键）").isEqualTo("ALREADY_RELEASED");
        assertThat(budget(run, 1, 2, q(rid + "a"), "0.2000", "pt-v1", "fx-v1").get("result_code"))
                .as("矩阵不变量②：释放后再结算 ⇒ 拒").isEqualTo("RELEASED_NOT_SETTLEABLE");

        assertThat(budget(run, 1, 1, q(rid + "b"), "0.2000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RESERVED");
        assertThat(budget(run, 1, 2, q(rid + "b"), "0.1500", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("SETTLED");
        assertThat(budget(run, 1, 3, q(rid + "b"), "0.1500", "pt-v1", "fx-v1").get("result_code"))
                .as("矩阵不变量②：结算后再释放 ⇒ 拒（同一预留⛔ 减两次）").isEqualTo("SETTLED_NOT_RELEASABLE");
        assertThat(budget(run, 1, 4, q(rid + "b"), "0.1500", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("PENDING");
        assertThat(budget(run, 1, 4, q(rid + "b"), "0.1500", "pt-v1", "fx-v1").get("result_code"))
                .as("矩阵行 4：待核账是一次性标记").isEqualTo("ALREADY_PENDING");
        assertThat(runCol(run, "CONCAT_WS('#',`budget_reserved`,`budget_settled`)", "v"))
                .as("待核账不动聚合值（kind=1 减、kind=2 结算的净额）").isEqualTo("0.0000#0.1500");

        long run2 = newRun();
        assertThat(lifecycle(run2, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String before2 = runState(run2);
        Map<String, String> cross = budget(run2, 1, 2, q(rid + "b"), "0.1500", "pt-v1", "fx-v1");
        assertThat(cross.get("result_code")).as("矩阵不变量①：跨 run 引用同一预留 ⇒ 拒")
                .isEqualTo("CROSS_RUN_RESERVATION");
        assertThat(runState(run2)).as("被拒的跨 run 引用不动 run2").isEqualTo(before2);
        assertThat(runCol(run, "CONCAT_WS('#',`budget_reserved`,`budget_settled`)", "v"))
                .as("也不动 run1").isEqualTo("0.0000#0.1500");
    }

    @Test
    void budgetRequiresFenceAndAccountingVersionsBeforeWritingAnything() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String before = runState(run);
        assertThat(budget(run, 7, 1, q("R-" + run + "-f"), "0.1000", "pt-v1", "fx-v1").get("result_code"))
                .as("fence 不符 ⇒ 拒（失权者写不进账务）").isEqualTo("STALE_FENCE");
        assertThat(budget(run, 1, 1, q("R-" + run + "-f"), "0.1000", "", "fx-v1").get("result_code"))
                .as("价格表版本必填（矩阵不变量③）").isEqualTo("PRECONDITION_FAILED");
        assertThat(budget(run, 1, 1, q("R-" + run + "-f"), "0.1000", "pt-v1", null).get("result_code"))
                .isEqualTo("PRECONDITION_FAILED");
        assertThat(budget(run, 1, 1, "NULL", "0.1000", "pt-v1", "fx-v1").get("result_code"))
                .as("op=1..4 预留号必填").isEqualTo("PRECONDITION_FAILED");
        assertThat(budget(run, 1, 6, q("R-" + run + "-f"), "0.1000", "pt-v1", "fx-v1").get("result_code"))
                .as("p_op 值域 1..5").isEqualTo("PRECONDITION_FAILED");
        assertThat(budget(run, 1, 1, q("R-" + run + "-f"), null, "pt-v1", "fx-v1").get("result_code"))
                .as("预留必须给金额（⛔ 平均成本代替）").isEqualTo("PRECONDITION_FAILED");
        assertThat(runState(run)).as("六发全拒 ⇒ 什么都没写").isEqualTo(before);
        assertThat(eventState(run)).isEqualTo("0|");
        assertThat(budget(run, 1, 1, q("R-" + run + "-f"), "0.1000", "pt-v1", "fx-v1").get("result_code"))
                .as("阳性对照：补齐入参后同一路就过得去").isEqualTo("RESERVED");
    }

    @Test
    void configureLimitIsRefusedByFourGatesAndLimitStaysTwoYuan() throws Exception {
        long run = newRun();
        assertThat(runCol(run, "`budget_limit`", "v")).isEqualTo("2.0000");
        Map<String, String> r = budget(run, 0, 5, "NULL", "9999.0000", "pt-v1", "fx-v1");
        assertThat(r.get("result_code")).as("值域门：请求体自报 9999 > 可信常数 2.0000 ⇒ 当场拒")
                .isEqualTo("VALUE_GATE_REFUSED");
        assertThat(r.get("rows_written")).isEqualTo("0");
        assertThat(runCol(run, "`budget_limit`", "v")).as("回读仍 2.0000").isEqualTo("2.0000");

        assertThat(budget(run, 0, 5, "NULL", "2.0000", "", "fx-v1").get("result_code"))
                .as("来源门：取不到价格表版本 ⇒ 派生不出限额 ⇒ 拒（⛔ 靠 DDL 默认值绕过钱闸）")
                .isEqualTo("SOURCE_GATE_REFUSED");
        assertThat(budget(run, 0, 5, "NULL", "1.0000", "pt-v1", "fx-v1").get("result_code"))
                .as("来源门：请求值 ≠ 服务端派生值 ⇒ 拒（限额来源⛔ 是请求体）").isEqualTo("SOURCE_GATE_REFUSED");
        assertThat(runCol(run, "`budget_limit`", "v")).isEqualTo("2.0000");

        long run2 = newRun();
        assertThat(lifecycle(run2, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(budget(run2, 1, 5, "NULL", "2.0000", "pt-v1", "fx-v1").get("result_code"))
                .as("阶段门：已领取（fence≠0 / 有持有者）⇒ 本路永久关闭").isEqualTo("PHASE_GATE_REFUSED");

        long run3 = newRun();
        assertThat(lifecycle(run3, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(budget(run3, 1, 1, q("R-" + run3 + "-1"), "0.1000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RESERVED");
        assertThat(budget(run3, 1, 5, "NULL", "2.0000", "pt-v1", "fx-v1").get("result_code"))
                .as("阶段门：已发生过账务活动 ⇒ 拒（卡 ⑪ 第二条）").isEqualTo("PHASE_GATE_REFUSED");
        assertThat(runCol(run3, "`budget_limit`", "v")).isEqualTo("2.0000");

        long run4 = newRun();
        Map<String, String> ok = budget(run4, 0, 5, "NULL", "2.0000", "pt-v1", "fx-v1");
        assertThat(ok.get("result_code")).as("阳性对照：四道门全过（派生值 = 2.0000）").isEqualTo("LIMIT_CONFIGURED");
        assertThat(ok.get("audit_rows")).as("配置写的是审计事件（⛔ 账务事件）").isEqualTo("1");
        assertThat(auditCount("run:" + run4 + ":BUDGET_CONFIGURE")).isEqualTo(1);
        assertThat(runCol(run4, "CONCAT_WS('#',`budget_limit`,`budget_currency`)", "v")).isEqualTo("2.0000#CNY");
        assertThat(scalarLong("SELECT COUNT(*) FROM mall.ops_diagnosis_event WHERE run_id=" + run4))
                .as("op=5 ⛔ 占 kind 域、⛔ 写账务事件").isEqualTo(0);
        Map<String, String> again = budget(run4, 0, 5, "NULL", "2.0000", "pt-v1", "fx-v1");
        assertThat(again.get("result_code")).as("一次性门：同 run 第二次 ⇒ 不静默改写").isEqualTo("ALREADY_CONFIGURED");
        assertThat(again.get("rows_written")).as("一次性门那一支不落写").isEqualTo("0");
        assertThat(runCol(run4, "`budget_limit`", "v")).as("第二次之后值不变").isEqualTo("2.0000");
        assertThat(auditCount("run:" + run4 + ":BUDGET_CONFIGURE")).as("第二次连审计都不补").isEqualTo(1);
    }

    @Test
    void reservedAmountUsesCeilingNotRoundAndRejectsNullLimit() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(scalar("SELECT CONCAT(CEILING(0.12344*10000)/10000,'|',ROUND(0.12344*10000)/10000)"))
                .as("预留额口径 = 向上取整（卡 8.13 ⑫ 对照读数并列盘）").isEqualTo("0.1235|0.1234");
        assertThat(budget(run, 1, 1, q("R-" + run + "-1"), "0.1235", "pt-v1", "fx-v1").get("budget_reserved"))
                .as("过程按调用方给的 CEILING 值记账").isEqualTo("0.1235");
        assertThat(errorOfRoot("INSERT INTO mall.ops_diagnosis_run(incident_id,budget_limit) VALUES(999999,NULL)"))
                .as("budget_limit NOT NULL（插 NULL ⇒ 1048）").contains("1048");
    }

    // ------------------------------------------------------------------
    // D 族：ops_approve_plan / ops_plan_transition（批准四列原子性 / 状态机边集 / 资格位一次性消费）
    // ------------------------------------------------------------------

    @Test
    void approveWritesFourColumnsAtomicallyAndConsumesEligibilityOnce() throws Exception {
        long plan = newPlan("'reconcile_order_payment'",
                "'{\"order_id\":1,\"amount\":\"9.90\",\"currency\":\"CNY\"}'", "'{\"paid\":true}'");
        assertThat(planCol(plan, "`status`")).as("草案只能取 DDL 默认 PLAN_READY(1)").isEqualTo("1");
        assertThat(planCol(plan, "`approval_eligible`")).as("资格位默认 0（只能由过程发）").isEqualTo("0");
        Map<String, String> tooEarly = approve(plan, 1, "human:ops");
        assertThat(tooEarly.get("result_code")).as("PLAN_READY 态批准 ⇒ 拒").isEqualTo("NOT_AWAITING_APPROVAL");
        assertThat(tooEarly.get("affected_rows")).isEqualTo("0");

        pushPlanToAwaitingApproval(plan);
        Map<String, String> wrongVersion = approve(plan, 2, "human:ops");
        assertThat(wrongVersion.get("result_code")).as("If-Match 版本不符 ⇒ 拒（返回实际版本）")
                .isEqualTo("VERSION_MISMATCH");
        assertThat(wrongVersion.get("actual_version")).isEqualTo("1");

        Map<String, String> ok = approve(plan, 1, "human:ops");
        assertThat(ok.get("result_code")).as("真实 ops_writer_admin 直接 CALL ⇒ 批准成功").isEqualTo("APPROVED");
        assertThat(ok.get("affected_rows")).isEqualTo("1");
        assertThat(planCol(plan, "CONCAT_WS('#',`status`,`approved_by`,IF(`approved_at` IS NOT NULL,1,0),"
                + "`approval_eligible`,IF(`approved_command_digest` IS NULL,0,1))"))
                .as("四列一原子 + 资格位归零").isEqualTo("4#human:ops#1#0#1");
        String digest = planCol(plan, "`approved_command_digest`");
        assertThat(digest).as("摘要形状 = sha256 hex").hasSize(64).matches("[0-9a-f]{64}");
        assertThat(auditCount("plan:" + plan + ":APPROVE:human:ops:v1")).as("批准审计同事务").isEqualTo(1);

        // 资格位一次性消费的实证：再走 approve 得 0 行且摘要逐字节不变（审批不可重开）
        Map<String, String> replay = approve(plan, 1, "human:another");
        assertThat(replay.get("result_code")).isEqualTo("ALREADY_APPROVED");
        assertThat(replay.get("affected_rows")).as("第二条 0 行").isEqualTo("0");
        assertThat(planCol(plan, "`approved_command_digest`")).as("摘要逐字节不变").isEqualTo(digest);
        assertThat(planCol(plan, "CONCAT_WS('#',`approved_by`,`approval_eligible`)"))
                .as("审批人与资格位都没被第二次覆盖").isEqualTo("human:ops#0");
        assertThat(auditCount("plan:" + plan + ":APPROVE:human:another:v1")).as("第二次不落审计").isEqualTo(0);
    }

    @Test
    void planTransitionRefusesEveryEdgeOutsideTheTable() throws Exception {
        long plan = newPlan("'reconcile_order_payment'", "'{\"order_id\":2}'", "'{}'");
        pushPlanToAwaitingApproval(plan);
        Map<String, String> approveViaTransition = transition(plan, 3, 4, "human:ops", "try-approve-bypass");
        assertThat(approveViaTransition.get("result_code"))
                .as("3→4 只能走 ops_approve_plan（四列一原子 + 摘要 + 资格消费）").isEqualTo("ILLEGAL_EDGE");
        assertThat(approveViaTransition.get("affected_rows")).isEqualTo("0");

        assertThat(transition(plan, 1, 2, "human:ops", "stale-declare").get("result_code"))
                .as("申报从态≠实际态 ⇒ 拒（防拿旧态骗过校验）").isEqualTo("FROM_MISMATCH");
        assertThat(transition(plan, 3, 11, "human:ops", "reject").get("result_code"))
                .isEqualTo("TRANSITIONED");
        assertThat(planCol(plan, "`approval_eligible`")).as("驳回收回资格位").isEqualTo("0");
        assertThat(transition(plan, 11, 3, "human:ops", "reopen").get("result_code"))
                .as("表外边：REJECTED→AWAITING_APPROVAL（审批不可重开）").isEqualTo("ILLEGAL_EDGE");
        assertThat(transition(plan, 11, 4, "human:ops", "reuse").get("result_code"))
                .as("表外边：REJECTED→APPROVED（复用旧批准）").isEqualTo("ILLEGAL_EDGE");
        assertThat(transition(plan, 11, 3, "", "x").get("result_code"))
                .as("p_actor 必填（可信身份）").isEqualTo("PRECONDITION_FAILED");
        assertThat(planCol(plan, "`status`")).as("四发被拒之后库里状态没动").isEqualTo("11");

        long p2 = newPlan("'reconcile_order_payment'", "'{\"order_id\":3}'", "'{}'");
        pushPlanToAwaitingApproval(p2);
        assertThat(approve(p2, 1, "human:ops").get("result_code")).isEqualTo("APPROVED");
        assertThat(transition(p2, 4, 5, "svc:admin", "execute").get("result_code")).isEqualTo("TRANSITIONED");
        assertThat(transition(p2, 5, 6, "svc:admin", "verify").get("result_code")).isEqualTo("TRANSITIONED");
        assertThat(transition(p2, 6, 7, "svc:admin", "resolved").get("result_code")).isEqualTo("TRANSITIONED");
        assertThat(transition(p2, 7, 6, "svc:admin", "backwards").get("result_code"))
                .as("终态往回走 ⇒ 表外").isEqualTo("ILLEGAL_EDGE");

        long p3 = newPlan("'reconcile_order_payment'", "'{\"order_id\":4}'", "'{}'");
        pushPlanToAwaitingApproval(p3);
        assertThat(approve(p3, 1, "human:ops").get("result_code")).isEqualTo("APPROVED");
        assertThat(transition(p3, 4, 10, "svc:verifier", "digest-mismatch").get("result_code"))
                .isEqualTo("TRANSITIONED");
        assertThat(planCol(p3, "`approval_eligible`")).as("转 STALE 收回资格位").isEqualTo("0");
        assertThat(transition(p3, 10, 3, "human:ops", "reopen").get("result_code"))
                .as("表外边：STALE→AWAITING_APPROVAL").isEqualTo("ILLEGAL_EDGE");
        assertThat(transition(p3, 10, 4, "human:ops", "reuse").get("result_code"))
                .as("表外边：STALE→APPROVED").isEqualTo("ILLEGAL_EDGE");

        // 审计可追：每一步合法迁移都留一条、被拒的一步不留（同事务写入）
        assertThat(scalar("SELECT GROUP_CONCAT(CONCAT(before_state,'>',after_state,':',`action`) ORDER BY id)"
                + " FROM mall.ops_audit_event WHERE event_key LIKE " + q("plan:" + p3 + ":%")))
                .as("p3 的迁移轨迹（含批准那一条 APPROVE）")
                .isEqualTo("1>2:PRECHECK,2>3:SUBMIT_APPROVAL,3>4:APPROVE,4>10:STALE");
        assertThat(scalarLong("SELECT COUNT(*) FROM mall.ops_audit_event WHERE event_key LIKE "
                + q("plan:" + plan + ":%"))).as("p1 只有三条成功迁移的审计（被拒的不留痕）").isEqualTo(3);
    }

    @Test
    void highPrivilegeStatusFlipWithoutEligibilityStillCannotBeApproved() throws Exception {
        long plan = newPlan("'reconcile_order_payment'", "'{\"order_id\":5}'", "'{}'");
        pushPlanToAwaitingApproval(plan);
        assertThat(transition(plan, 3, 11, "human:ops", "reject").get("result_code")).isEqualTo("TRANSITIONED");
        assertThat(planCol(plan, "`approval_eligible`")).isEqualTo("0");

        // 高权反例：root 直改 status 拨回 AWAITING_APPROVAL，不动资格位/版本/摘要
        String flip = "UPDATE mall.ops_repair_plan SET `status`=3 WHERE id=" + plan;
        assertThat(errorOfRoot(flip)).as("前置：高权确实拨得回去（拨不回去 ⇒ 下面那条断言恒真）").isNull();
        assertThat(planCol(plan, "`status`")).isEqualTo("3");

        Map<String, String> r = approve(plan, 1, "human:sneaky");
        assertThat(r.get("result_code")).as("资格位=0 ⇒ 仍拒（识别依据是资格位，不是当前态）")
                .isEqualTo("NOT_ELIGIBLE");
        assertThat(r.get("affected_rows")).isEqualTo("0");
        assertThat(r.get("approval_eligible")).as("过程返回实际资格位").isEqualTo("0");
        assertThat(planCol(plan, "IFNULL(`approved_command_digest`,'N')")).as("摘要仍为空").isEqualTo("N");
        assertThat(planCol(plan, "IFNULL(`approved_by`,'N')")).isEqualTo("N");
        assertThat(auditCount("plan:" + plan + ":APPROVE:human:sneaky:v1")).as("被拒的批准不落审计").isEqualTo(0);
        // 对账语义：过程识别不出「这行曾被驳回」，能发现的是现库 status 与最近一条合法迁移记录不一致
        assertThat(scalar("SELECT CONCAT(`status`,' vs 最近合法迁移 →',after_state,'/') FROM mall.ops_repair_plan p"
                + " JOIN mall.ops_audit_event a ON a.event_key LIKE " + q("plan:" + plan + ":%")
                + " WHERE p.id=" + plan + " AND a.id=(SELECT MAX(id) FROM mall.ops_audit_event"
                + " WHERE event_key LIKE " + q("plan:" + plan + ":%") + ")"))
                .as("对账能发现的形状：现库 3 而轨迹终点 11").startsWith("3 vs 最近合法迁移 →11");

        // 正向对照：同形状但资格位由过程合法发放的下一枚计划批得动（否则上面那条「拒」是无条件成立的空断言）
        long sibling = newPlan("'reconcile_order_payment'", "'{\"order_id\":6}'", "'{}'");
        pushPlanToAwaitingApproval(sibling);
        assertThat(approve(sibling, 1, "human:ops").get("result_code")).isEqualTo("APPROVED");
    }

    @Test
    void privilegedDirectCallSucceedsByDesignSoDbDoesNotClaimApprovalIsUnbypassable() throws Exception {
        // 统一预期：直接 CALL 的期望就是过程会成功（EXECUTE 是有意授的，DEFINER 语义下 CURRENT_USER() 是定义者），
        // 「人工审批不可绕过」由应用层 + 认证层保证，数据库侧不承诺。本用例只证能证的事：
        // 非法迁移被拒（上一条已证）+ 摘要/资格位生效（上一条已证）+ 审计可追 + 未越业务表。
        long plan = newPlan("'reconcile_order_payment'", "'{\"order_id\":7}'", "'{}'");
        pushPlanToAwaitingApproval(plan);
        Map<String, String> r = approve(plan, 1, "self-declared-anyone");
        assertThat(r.get("result_code")).as("期望=过程会成功").isEqualTo("APPROVED");
        assertThat(planCol(plan, "`approved_by`")).as("库记的是入参自报身份 ⇒ 识别不出调用者（定界依据）")
                .isEqualTo("self-declared-anyone");
        assertThat(scalarLong("SELECT COUNT(*) FROM mall.ops_audit_event WHERE event_key LIKE "
                + q("plan:" + plan + ":%"))).as("审计可追（1→2 / 2→3 / APPROVE 三条）").isEqualTo(3);
        assertThat(rowFingerprint("ops_repair_plan", plan)).contains("status=4");
    }

    // ------------------------------------------------------------------
    // E 族：ops_lock_execution_auth 的行锁与逐过程回滚语义
    // ------------------------------------------------------------------

    @Test
    void lockExecutionAuthHoldsTheRowLockUntilTheCallerCommitsOrRollsBack() throws Exception {
        long plan = newPlan("'reconcile_order_payment'", "'{\"order_id\":8}'", "'{}'");
        long exec = newExecution(plan, 8L);

        try (Connection caller = as(MYSQL.getUsername(), MYSQL.getPassword())) {
            caller.setAutoCommit(false);
            Map<String, String> r = callOn(caller, "ops_lock_execution_auth",
                    q1(exec), q1(plan), "1", "8", "0");
            assertThat(r.get("auth_code")).as("portal 替身账号只有 EXECUTE 也拿得到依据").isEqualTo("AUTH_OK");
            String err;
            long waited;
            long t0 = System.currentTimeMillis();
            try (Connection other = root(); Statement s = other.createStatement()) {
                s.execute("SET SESSION innodb_lock_wait_timeout = 2");
                try (ResultSet rs = s.executeQuery(
                        "SELECT id FROM mall.ops_repair_execution WHERE id=" + exec + " FOR UPDATE")) {
                    rs.next();
                    err = null;
                } catch (SQLException e) {
                    err = e.getErrorCode() + ":" + e.getMessage();
                }
            }
            waited = System.currentTimeMillis() - t0;
            assertThat(err).as("🔴 调用方事务没结束 ⇒ 另一连接取同一行的冲突锁必须等待/失败（1205）")
                    .isNotNull().contains("1205");
            assertThat(waited).as("确实等过（没等=没锁=判据恒真）：实测 %d ms", waited).isGreaterThan(1500L);

            caller.commit();
            try (Connection other = root(); Statement s = other.createStatement()) {
                s.execute("SET SESSION innodb_lock_wait_timeout = 5");
                try (ResultSet rs = s.executeQuery(
                        "SELECT id FROM mall.ops_repair_execution WHERE id=" + exec + " FOR UPDATE")) {
                    assertThat(rs.next()).as("提交之后锁才释放 ⇒ 另一连接拿得到").isTrue();
                }
                s.execute("ROLLBACK");
            }
        }
        // 回滚那一发：调用方回滚之后锁同样要释放
        try (Connection caller = as(MYSQL.getUsername(), MYSQL.getPassword())) {
            caller.setAutoCommit(false);
            assertThat(callOn(caller, "ops_lock_execution_auth", q1(exec), q1(plan), "1", "8", "0")
                    .get("auth_code")).isEqualTo("AUTH_OK");
            caller.rollback();
        }
        try (Connection other = root(); Statement s = other.createStatement()) {
            s.execute("SET SESSION innodb_lock_wait_timeout = 5");
            try (ResultSet rs = s.executeQuery(
                    "SELECT id FROM mall.ops_repair_execution WHERE id=" + exec + " FOR UPDATE")) {
                assertThat(rs.next()).as("回滚之后另一连接拿得到").isTrue();
            }
            s.execute("ROLLBACK");
        }
    }

    @Test
    void lockExecutionAuthReturnsEveryFrozenBasisAndChangesNoColumn() throws Exception {
        long plan = newPlan("'reconcile_order_payment'",
                "'{\"order_id\":9,\"amount\":\"1.20\",\"currency\":\"CNY\"}'", "'{\"paid\":true}'");
        long exec = newExecution(plan, 9L);
        String beforeExec = rowFingerprint("ops_repair_execution", exec);
        String beforePlan = rowFingerprint("ops_repair_plan", plan);
        String counters = scalar("SELECT CONCAT_WS('#',(SELECT COUNT(*) FROM mall.ops_audit_event),"
                + "(SELECT COUNT(*) FROM mall.ops_diagnosis_event),(SELECT COUNT(*) FROM mall.ops_reconcile_receipt))");

        Map<String, String> r = callOn(as(MYSQL.getUsername(), MYSQL.getPassword()),
                "ops_lock_execution_auth", q1(exec), q1(plan), "1", "9", "0");
        assertThat(r.get("auth_code")).isEqualTo("AUTH_OK");
        assertThat(r.get("auth_ok")).isEqualTo("1");
        assertThat(r.get("frozen_plan_id")).isEqualTo(String.valueOf(plan));
        assertThat(r.get("frozen_plan_version")).isEqualTo("1");
        assertThat(r.get("frozen_order_id")).isEqualTo("9");
        assertThat(r.get("frozen_action")).isEqualTo("reconcile_order_payment");
        assertThat(r.get("actual_status")).as("返回实际状态而非入参").isEqualTo("1");
        assertThat(r.get("actual_fence")).isEqualTo("0");
        assertThat(r.get("expect_fence")).isEqualTo("0");
        assertThat(r.get("params_digest")).hasSize(64);
        assertThat(r.get("params_snapshot")).contains("order_id");
        assertThat(r.get("preconditions_snapshot")).contains("paid");
        assertThat(r.get("idempotency_key")).isEqualTo(plan + ":reconcile_order_payment:1");
        assertThat(r.get("reason")).as("五项全中的读数").contains("五项全中");

        assertThat(rowFingerprint("ops_repair_execution", exec)).as("🔴 逐列比对：一枚列都没改").isEqualTo(beforeExec);
        assertThat(rowFingerprint("ops_repair_plan", plan)).as("计划行也没动").isEqualTo(beforePlan);
        assertThat(scalar("SELECT CONCAT_WS('#',(SELECT COUNT(*) FROM mall.ops_audit_event),"
                + "(SELECT COUNT(*) FROM mall.ops_diagnosis_event),(SELECT COUNT(*) FROM mall.ops_reconcile_receipt))"))
                .as("三张追加表也没多行").isEqualTo(counters);

        // 错一项就拒，并把错在哪一项点名回来（portal 拿这套读数去决定「不许执行」）
        Map<String, String> badFence = callOn(as(MYSQL.getUsername(), MYSQL.getPassword()),
                "ops_lock_execution_auth", q1(exec), q1(plan), "1", "9", "7");
        assertThat(badFence.get("auth_code")).isEqualTo("AUTH_MISMATCH");
        assertThat(badFence.get("reason")).contains("fence 0<>7");
        assertThat(callOn(as(MYSQL.getUsername(), MYSQL.getPassword()), "ops_lock_execution_auth",
                q1(exec), q1(plan), "1", "999", "0").get("reason")).contains("order_id 9<>999");
        assertThat(callOn(as(MYSQL.getUsername(), MYSQL.getPassword()), "ops_lock_execution_auth",
                q1(exec), "424242", "1", "9", "0").get("reason")).contains("plan_id");
        // 不存在的 execution_id 用例不在本方法断（由
        // regressionThreeMissingExecutionRowFailsClosed() 覆盖）：这里只管「在位的行必须逐项返回冻结依据」这一侧
        assertThat(rowFingerprint("ops_repair_execution", exec)).isEqualTo(beforeExec);
    }
    // ------------------------------------------------------------------
    // 三条历史缺陷的回归用例（修复落在交付脚本里；这里把「修好了」钉成固定读数，
    // 不靠测试侧改动环境凑通过）。采集点 = @BeforeAll 里脚本刚灌完那一刻；
    // 本类已没有 ALTER DATABASE、补授列这两步。
    // ------------------------------------------------------------------

    /**
     * 回归一：字符串形参、函数返回值、字符串局部变量逐条显式钉
     * {@code CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci}（47 处）。
     *
     * <p>决定性读数不是 {@code ROUTINES.COLLATION_CONNECTION}（它对了对象仍可能调不动），
     * 而是 {@code PARAMETERS.COLLATION_NAME} —— 修复前它跟的是库默认。守卫容器的库默认刻意保持
     * 镜像默认 {@code utf8mb4_0900_ai_ci} 不动：库默认与目标排序规则不同的环境才量得出钉子是否生效
     * （真实业务库的默认恰好与目标一致，缺陷在那里不发作纯属环境巧合，不能作为依据）。
     *
     * <p>三路读数同批采集：结构（PARAMETERS/ROUTINES 两列读数）+ 脚本原文（钉数）+ 行为（真实调用）。
     */
    @Test
    void regressionOneRoutineStringInterfaceCollationIsPinnedNotFollowingDatabaseDefault() throws Exception {
        assertThat(shippedDbDefaultCollation)
                .as("前置：容器库默认仍是镜像默认（本类⛔ 不再 ALTER DATABASE 去迁就交付件）")
                .isEqualTo("utf8mb4_0900_ai_ci");
        assertThat(shippedColumnCollation)
                .as("ops_diagnosis_run.worker_owner 的排序规则（DDL 逐字写的 unicode_ci）")
                .isEqualTo("utf8mb4_unicode_ci");
        assertThat(shippedRoutineCollation)
                .as("MO-M1f 那一修照旧成立：例程 collation_connection 去重 = unicode_ci")
                .isEqualTo("utf8mb4_unicode_ci");
        assertThat(shippedParamCollation)
                .as("🔴 承重读数翻转：修复前这里 = utf8mb4_0900_ai_ci（跟库默认），现在必须是表那一枚")
                .isEqualTo("utf8mb4_unicode_ci");
        assertThat(shippedStringInterfaceCount)
                .as("字符接口枚数 = 24 枚字符串形参 + 1 枚函数返回值（真源 PARAMETERS；沿革 12+1 → MO-D104-5 加 p_actor → 2026-10-26 三枚补登记过程 +12）")
                .isEqualTo("25");
        assertThat(shippedCollationMismatchCount)
                .as("🔴 与 ops 列排序规则不同的接口枚数 ⇒ 修复前 = 12，现在必须 0")
                .isEqualTo("0");
        // 脚本原文证据：显式钉的总处数，以及那条曾经静默漏钉的 RETURNS（统计工具自报的读数漏掉了它）
        String script = MallMysqlContainer.readSql(USER_SCRIPT);
        assertThat(countMatches(Pattern.compile("CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"), script))
                .as("§3 显式字符序处数 = 现测 71（沿革：51 = 12 形参 + 1 返回值 + 38 局部变量；2026-10-26 三枚补登记过程各带形参/局部变量显式钉）").isEqualTo(71);
        assertThat(script).as("返回值那一枚是工具自报读数里漏过的那一行 ⇒ 单独立一条原文判据")
                .contains("RETURNS CHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        // 行为侧（三路读数的第三路）：原先当场 1267 的两条 CALL，现在两个身份都得跑通
        assertThat(shippedAppendError)
                .as("修复前 = 1267 Illegal mix of collations（真持有者的 append 压根没跑到守卫逻辑）")
                .isNull();
        assertThat(shippedAppendErrorAsRoot)
                .as("同一条换 root 也跑通 ⇒ 与账号无关，原先的 1267 是对象本身不可用")
                .isNull();
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code"))
                .as("阳性对照：领取那一路（字符串形参进 WHERE）在库默认=0900 的库里跑得动").isEqualTo("CLAIMED");
        assertThat(append(run, "worker-A", 1, "regression-one", q("{}")).get("result_code"))
                .as("同一条 append 现在落 APPENDED（形参与局部变量都钉住了）").isEqualTo("APPENDED");
    }

    @Test
    void regressionTwoBudgetCurrencyIsGrantedSoConfigurePathReachesSuccessBranch() throws Exception {
        assertThat(shippedOpFiveError)
                .as("🔴 D-M1e-2 翻转：修复前这里 = 1143 且消息点到 budget_currency（四道门全过仍写不下去），现在整发不带错")
                .isNull();
        String g61 = "";
        String g60 = "";
        for (String line : MallMysqlContainer.readSql(USER_SCRIPT).split("\n")) {
            // 脚本里这些标记是单引号字面量（'G-61'）；拿双引号形式的 "G-61" 去找永远得到空串，断言就变成无条件成立
            // （症状：断言报 «actual: "" to contain "budget_limit"» —— 是提取代码坏了，不是脚本坏了）
            if (line.contains("'G-61'")) {
                g61 = line;
            }
            if (line.contains("'G-60'")) {
                g60 = line;
            }
        }
        assertThat(g60).as("同一条提取的阳性对照：G-60 那行必须提得出来（提不出来＝提取坏了）").isNotEmpty();
        assertThat(g61).as("仓内级证据：G-61 现在既含 budget_limit 也含 budget_currency")
                .isNotEmpty().contains("budget_limit").contains("budget_currency");
        assertThat(definerUpdateGrantsOnRun())
                .as("有效权限侧（🔴 这条现在由交付脚本自己给到，⛔ 本类不再补授）").contains("budget_currency");
        long run = newRun();
        assertThat(budget(run, 0, 5, "NULL", "2.0000", "pt-v1", "fx-v1").get("result_code"))
                .as("成功支路本身就绪 ⇒ 缺的只是授权清单，现在清单补齐了").isEqualTo("LIMIT_CONFIGURED");
        // 常驻守卫对照：限额不能被调用参数抬高（同一条 op=5 换一个更大的数 ⇒ 仍拒且值不动）
        long run2 = newRun();
        assertThat(budget(run2, 0, 5, "NULL", "9999.0000", "pt-v1", "fx-v1").get("result_code"))
                .as("值域门仍生效 ⇒ 补授权没有把四道门弄松").isEqualTo("VALUE_GATE_REFUSED");
        assertThat(scalar("SELECT CAST(budget_limit AS CHAR) FROM mall.ops_diagnosis_run WHERE id=" + run2))
                .as("被拒那一发逐字节没写进去").isEqualTo("2.0000");
    }

    /**
     * 回归三：{@code ops_lock_execution_auth} 原先声明了 {@code v_found DEFAULT 1} 却漏了
     * {@code DECLARE CONTINUE HANDLER FOR NOT FOUND} ⇒ 查不到行时 {@code v_found} 恒 1 ⇒ ELSE 里五个
     * {@code IF(<>)} 全因 NULL 不成立 ⇒ {@code CONCAT_WS} 得空串 ⇒ 被「空原因」那条兜回判成 {@code AUTH_OK}
     * （portal 拿 {@code auth_ok=1} 就当授权通过去执行，而全部冻结依据是 NULL）。
     *
     * <p>修复后：缺行 ⇒ {@code NO_SUCH_EXECUTION / auth_ok=0}（失败关闭）。
     * 在位的行 ⇒ {@code AUTH_OK} 且依据逐项非空，那条正向对照常驻在
     * {@link #lockExecutionAuthReturnsEveryFrozenBasisAndChangesNoColumn()}。
     */
    @Test
    void regressionThreeMissingExecutionRowFailsClosed() throws Exception {
        assertThat(shippedMissingExecAuthCode)
                .as("🔴 翻转：修复前回 AUTH_OK（设计要求 NO_SUCH_EXECUTION），现在交付态就是这个")
                .isEqualTo("NO_SUCH_EXECUTION");
        assertThat(shippedMissingExecAuthOk)
                .as("auth_ok=0 ⇒ portal 拿不到「授权通过」").isEqualTo("0");
        assertThat(shippedMissingExecFrozenPlan).as("依据为空这一侧照旧成立（现在是配 auth_ok=0 的合法形状）").isNull();
        assertThat(scalar("SELECT IF(ROUTINE_DEFINITION LIKE '%CONTINUE HANDLER FOR NOT FOUND%'"
                + ",'HAS_HANDLER','NO_HANDLER') FROM information_schema.ROUTINES"
                + " WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_NAME='ops_lock_execution_auth'"))
                .as("结构侧翻转：这一枚体内现在声明了 handler（修复前 = NO_HANDLER）")
                .isEqualTo("HAS_HANDLER");
        assertThat(scalar("SELECT IF(ROUTINE_DEFINITION LIKE '%CONTINUE HANDLER FOR NOT FOUND%'"
                + ",'HAS_HANDLER','NO_HANDLER') FROM information_schema.ROUTINES"
                + " WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_NAME='ops_event_append'"))
                .as("结构对照（阳性）：ops_event_append 体内同样声明 ⇒ 不是本容器把定义截断了")
                .isEqualTo("HAS_HANDLER");
        // 行为侧再发一次并核到列：缺行那一发只许带 auth_ok=0，且五项冻结依据全空
        Map<String, String> ghost = callOn(as(MYSQL.getUsername(), MYSQL.getPassword()),
                "ops_lock_execution_auth", "98765432", "1", "1", "1", "0");
        assertThat(ghost.get("reason")).as("失败关闭的报文要点到 execution_id").contains("execution_id=98765432");
        assertThat(ghost.get("frozen_plan_version")).isNull();
        assertThat(ghost.get("frozen_order_id")).isNull();
        assertThat(ghost.get("frozen_action")).isNull();
        assertThat(ghost.get("actual_status")).isNull();
        assertThat(ghost.get("params_digest")).isNull();
        // 正向对照（同一条过程，真实在位的行）：确认修复没有把 handler 写成「谁都拒绝」
        long plan = newPlan("'reconcile_order_payment'",
                "'{\"order_id\":77,\"amount\":\"1.20\",\"currency\":\"CNY\"}'", "'{\"paid\":true}'");
        long exec = newExecution(plan, 77L);
        Map<String, String> real = callOn(as(MYSQL.getUsername(), MYSQL.getPassword()),
                "ops_lock_execution_auth", q1(exec), q1(plan), "1", "77", "0");
        assertThat(real.get("auth_code")).as("在位的行必须仍走 AUTH_OK").isEqualTo("AUTH_OK");
        assertThat(real.get("auth_ok")).isEqualTo("1");
        assertThat(real.get("frozen_plan_id")).isEqualTo(String.valueOf(plan));
        assertThat(real.get("frozen_action")).isEqualTo("reconcile_order_payment");
        assertThat(real.get("params_digest")).hasSize(64);
        // 第三种形状：行在、但 order_id 不匹配 ⇒ 仍要失败关闭（证明 handler 没有把 IF 链一起短路掉）
        Map<String, String> mismatch = callOn(as(MYSQL.getUsername(), MYSQL.getPassword()),
                "ops_lock_execution_auth", q1(exec), q1(plan), "1", "78", "0");
        assertThat(mismatch.get("auth_code")).as("核对不过 ⇒ AUTH_MISMATCH，⛔ 不是 AUTH_OK 也不是 NO_SUCH_EXECUTION")
                .isEqualTo("AUTH_MISMATCH");
        assertThat(mismatch.get("auth_ok")).isEqualTo("0");
        assertThat(mismatch.get("reason")).contains("order_id");
    }

    // ------------------------------------------------------------------
    // E 族（续）：调用方回滚 / 提交 的可见性
    // ------------------------------------------------------------------

    /** 过程调用探针：在**调用方给的连接**里做一次 CALL，返回那一行的结果集。 */
    private interface CallProbe {
        Map<String, String> run(Connection c) throws Exception;
    }

    /** 状态读数：连接为 null ⇒ 另开一条连接（=「另一连接的读数」），非 null ⇒ 读调用方自己那条。 */
    private interface StateRead {
        String read(Connection c) throws Exception;
    }

    /**
     * 每枚有写副作用的过程都要过这套步骤（少任何一步都可能把「压根没写」读成「回滚干净」）：
     * ① 事务内 CALL ⇒ 过程码是成功码；② 同连接读 ⇒ 已变（证明真的写了）；③ 另一连接读 ⇒ 仍旧值（真的没提交）；
     * ④ ROLLBACK ⇒ 另一连接读回原状；⑤ 再 CALL + COMMIT ⇒ 全部一起可见（不允许半提交）。
     */
    private static void rollbackRemovesAndCommitApplies(String label, String user, String pwd,
                                                        StateRead fp, CallProbe probe, String expectedCode)
            throws Exception {
        String s0 = fp.read(null);
        try (Connection c = as(user, pwd)) {
            c.setAutoCommit(false);
            assertThat(probe.run(c).get("result_code"))
                    .as("%s：事务内那一发必须真做成（否则「回滚后消失」是恒真）", label).isEqualTo(expectedCode);
            assertThat(fp.read(c)).as("%s：未提交时同连接已读到变化（过程确实写了）", label).isNotEqualTo(s0);
            assertThat(fp.read(null)).as("%s：未提交时另一连接读到的是旧值", label).isEqualTo(s0);
            c.rollback();
            assertThat(fp.read(null)).as("%s：调用方回滚 ⇒ 该过程写的一切一起消失", label).isEqualTo(s0);
        }
        try (Connection c = as(user, pwd)) {
            c.setAutoCommit(false);
            assertThat(probe.run(c).get("result_code")).as("%s：提交那一发", label).isEqualTo(expectedCode);
            c.commit();
            assertThat(fp.read(null)).as("%s：调用方提交 ⇒ 状态+事件+账务一起可见", label).isNotEqualTo(s0);
        }
    }

    @Test
    void eventAppendRollbackRemovesBothSeqAndEventRow() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        rollbackRemovesAndCommitApplies("ops_event_append", "ops_writer", writerPwd,
                c -> runWorldOn(c, run),
                c -> callOn(c, "ops_event_append", q1(run), q("worker-A"), "1", q("agent.message"),
                        q("agent-diagnoser"), "NULL", "'{\"turn\":1}'"),
                "APPENDED");
        assertThat(eventState(run)).as("序号与事件行同一次提交（⛔ 事件插了、水位没动）")
                .isEqualTo("1|1:agent.message:1");
        assertThat(runCol(run, "`last_event_seq`", "s")).isEqualTo("1");
    }

    @Test
    void budgetReserveRollbackRemovesAggregateEventAndSeqTogether() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        rollbackRemovesAndCommitApplies("ops_budget_apply(op=1)", "ops_writer", writerPwd,
                c -> runWorldOn(c, run),
                c -> callOn(c, "ops_budget_apply", ba(run, 1, 1, q("R-" + run + "-1"), "0.3000", "pt-v1", "fx-v1")),
                "RESERVED");
        String state = runState(run);
        assertThat(state).as("聚合值/序号/账务事件三件一起落").contains("#1#2.0000#0.3000#0.0000#0");
        assertThat(eventState(run)).isEqualTo("1|1:budget_reserved:2");
    }

    @Test
    void overBudgetSettleRollbackKeepsTheStopFlagAndEventAtomic() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(budget(run, 1, 1, q("R-" + run + "-1"), "0.3000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RESERVED");
        String before = runWorldOn(null, run);
        try (Connection c = as("ops_writer", writerPwd)) {
            c.setAutoCommit(false);
            assertThat(callOn(c, "ops_budget_apply", ba(run, 1, 2, q("R-" + run + "-1"), "2.5000", "pt-v1", "fx-v1"))
                    .get("result_code")).as("超额结算是「照实入账」那一支，不是失败").isEqualTo("SETTLED");
            c.rollback();
            assertThat(runWorldOn(null, run)).as("回滚 ⇒ settled / overrun / 账务事件 / 停止位审计一起回到改前")
                    .isEqualTo(before);
            assertThat(runCol(run, "`budget_overrun`", "v")).isEqualTo("0");
            assertThat(auditCount("run:" + run + ":BUDGET_STOP")).as("停止位审计也回滚了").isEqualTo(0);
        }
        // 提交那一发：三件一起可见（不允许出现「settled 涨了但 overrun 还是 0」的半提交）
        try (Connection c = as("ops_writer", writerPwd)) {
            c.setAutoCommit(false);
            assertThat(callOn(c, "ops_budget_apply", ba(run, 1, 2, q("R-" + run + "-1"), "2.5000", "pt-v1", "fx-v1"))
                    .get("result_code")).isEqualTo("SETTLED");
            c.commit();
        }
        assertThat(runCol(run, "CONCAT_WS('#',`budget_settled`,`budget_overrun`,`budget_reserved`)", "v"))
                .isEqualTo("2.5000#1#0.0000");
        assertThat(eventState(run)).isEqualTo("2|1:budget_reserved:2,2:budget_settled:2");
        assertThat(auditCount("run:" + run + ":BUDGET_STOP")).isEqualTo(1);
    }

    @Test
    void runFinishRollbackRemovesSnapshotStatusAndTerminalEventTogether() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        final String snap = "'{\"agents\":[{\"role\":\"diagnoser\"}],\"messages\":[],\"step_trace\":[]}'";
        rollbackRemovesAndCommitApplies("ops_run_lifecycle(op=4)", "ops_writer", writerPwd,
                c -> runWorldOn(c, run),
                c -> callOn(c, "ops_run_lifecycle", lc(run, 4, "worker-A", 600, 1, 3, snap)),
                "FINISHED");
        assertThat(eventState(run)).as("终态事件与终态 status 同一次提交").isEqualTo("1|1:run_completed:1");
        assertThat(runState(run)).startsWith("3#").contains("#1#");
    }

    @Test
    void approveAndTransitionRollbackRemovesColumnsAndAuditTogether() throws Exception {
        long plan = newPlan("'reconcile_order_payment'", "'{\"order_id\":21}'", "'{}'");
        rollbackRemovesAndCommitApplies("ops_plan_transition(1→2)", "ops_writer_admin", writerAdminPwd,
                c -> planWorldOn(c, plan),
                c -> callOn(c, "ops_plan_transition", q1(plan), "1", "2", q("human:ops"), q("precheck")),
                "TRANSITIONED");
        assertThat(planCol(plan, "`status`")).isEqualTo("2");

        // 推到待审态之后，「批准」才是有写副作用的那一发；拿一次拒绝（NOT_AWAITING_APPROVAL）去喂回滚探针，
        // 失败读出来的是「工装把拒绝当写入」，与被测过程无关
        assertThat(transition(plan, 2, 3, "human:ops", "submit").get("result_code")).isEqualTo("TRANSITIONED");
        String before = planWorldOn(null, plan);
        try (Connection c = as("ops_writer_admin", writerAdminPwd)) {
            c.setAutoCommit(false);
            assertThat(callOn(c, "ops_approve_plan", q1(plan), "1", q("human:ops"), "1").get("result_code"))
                    .isEqualTo("APPROVED");
            assertThat(planWorldOn(c, plan)).as("事务内已写到（阳性对照）").isNotEqualTo(before);
            c.rollback();
            assertThat(planWorldOn(null, plan)).as("回滚 ⇒ 四列 + 资格位 + 审计一起回到改前").isEqualTo(before);
            assertThat(planCol(plan, "IFNULL(`approved_command_digest`,'N')")).isEqualTo("N");
            assertThat(planCol(plan, "`approval_eligible`")).as("资格位的消费也跟着回滚（同事务）").isEqualTo("1");
        }
        rollbackRemovesAndCommitApplies("ops_approve_plan(提交一发)", "ops_writer_admin", writerAdminPwd,
                c -> planWorldOn(c, plan),
                c -> callOn(c, "ops_approve_plan", q1(plan), "1", q("human:ops"), "1"),
                "APPROVED");
        assertThat(planCol(plan, "`approval_eligible`")).as("提交之后资格位归零").isEqualTo("0");
    }

    // ------------------------------------------------------------------
    // F 族：ops_compute_command_digest（边界对抗样本 + 真实写入语句内可调用）
    // ------------------------------------------------------------------

    /** 用高权 UPDATE 换 params 做样本；不能拿两枚不同主键的计划比摘要（digest 覆盖 incident_id/version，那样比出来的差异不是字段的差异）。 */
    private static String digestWithParams(long planId, String paramsLit) {
        String err = errorOfRoot("UPDATE mall.ops_repair_plan SET params=" + paramsLit + " WHERE id=" + planId);
        assertThat(err).as("样本写入成功（params=%s）", trim(paramsLit, 70)).isNull();
        return digestOf(planId);
    }

    @Test
    void digestSeparatesBoundarySamplesAndNormalizesDecimalScaleByDesign() throws Exception {
        // 每组样本都打在同一枚行上、只换那一列：摘要覆盖 incident_id/version/risk_level，
        // 拿两枚不同主键的计划互比，比出来的是「行不同」而不是「字段不同」（最具迷惑性的空断言）。
        Map<String, String> actionPair = new LinkedHashMap<>();
        long plan = newPlan("'A|B'", BASE_PARAMS, "'{\"paid\":true}'");
        String dPipe = digestOf(plan);
        assertThat(dPipe).as("摘要是 sha256 hex").hasSize(64).matches("[0-9a-f]{64}");
        actionPair.put("action=A|B", dPipe);
        assertThat(digestOf(plan)).as("同一行连调两次 ⇒ 同一枚（纯函数、无副作用）").isEqualTo(dPipe);
        assertThat(errorOfRoot("UPDATE mall.ops_repair_plan SET action='AB' WHERE id=" + plan)).isNull();
        actionPair.put("action=AB", digestOf(plan));
        assertThat(errorOfRoot("UPDATE mall.ops_repair_plan SET action='A|B' WHERE id=" + plan)).isNull();
        assertThat(digestOf(plan)).as("字段拨回来 ⇒ 摘要也拨回来（差异只来自字段本身）").isEqualTo(dPipe);
        assertThat(new LinkedHashSet<>(actionPair.values())).as("`A|B` 与 `AB` 必须不同摘要").hasSize(2);

        long p2 = newPlan("'reconcile_order_payment'", BASE_PARAMS, "'{\"paid\":true}'");
        Map<String, String> samples = new LinkedHashMap<>();
        samples.put("order_id=INT 1", digestWithParams(p2, BASE_PARAMS));
        samples.put("order_id=STR 引号1", digestWithParams(p2,
                q("{\"order_id\":\"1\",\"amount\":\"99.10\",\"currency\":\"CNY\"}")));
        samples.put("amount=STR 99.1", digestWithParams(p2,
                q("{\"order_id\":1,\"amount\":\"99.1\",\"currency\":\"CNY\"}")));
        samples.put("order_id ABSENT", digestWithParams(p2, q("{\"amount\":\"99.10\",\"currency\":\"CNY\"}")));
        samples.put("order_id 显式 null", digestWithParams(p2,
                q("{\"order_id\":null,\"amount\":\"99.10\",\"currency\":\"CNY\"}")));
        samples.put("order_id 空串", digestWithParams(p2,
                q("{\"order_id\":\"\",\"amount\":\"99.10\",\"currency\":\"CNY\"}")));
        samples.put("非关键键 ab:c", digestWithParams(p2,
                q("{\"order_id\":1,\"amount\":\"99.10\",\"currency\":\"CNY\",\"ab\":\"c\"}")));
        samples.put("非关键键 a:bc", digestWithParams(p2,
                q("{\"order_id\":1,\"amount\":\"99.10\",\"currency\":\"CNY\",\"a\":\"bc\"}")));
        samples.put("params 列本身 NULL", digestWithParams(p2, "NULL"));
        samples.put("params 空对象", digestWithParams(p2, "'{}'"));
        Set<String> distinct = new LinkedHashSet<>(samples.values());
        assertThat(distinct).as("十枚 params 样本必须各不相等（分隔符/长度前缀/类型标签/三态都真生效）；键=%s",
                samples.keySet()).hasSize(samples.size());
        for (Map.Entry<String, String> e : samples.entrySet()) {
            System.out.println("[F-样本] " + e.getKey() + " -> " + e.getValue());
        }

        // 反向对照（不是缺陷，是刻意设计）：金额作为 JSON 数字时 99.10 与 99.1 归一到同一摘要
        String dNum10 = digestWithParams(p2, q("{\"order_id\":1,\"amount\":99.10,\"currency\":\"CNY\"}"));
        String dNum1 = digestWithParams(p2, q("{\"order_id\":1,\"amount\":99.1,\"currency\":\"CNY\"}"));
        assertThat(dNum10).as("JSON 数字形态的 99.10 与 99.1 同摘要（实现里明写「先按 v1 标度归一」）")
                .isEqualTo(dNum1);
        assertThat(dNum1).as("但数字形态与十进制字符串形态不同串（DEC vs STR）")
                .isNotEqualTo(samples.get("order_id=INT 1"));

        // 超界形状必须当场报错：SIGNAL 只会出现在调用函数那一发上，探针打 SELECT func()，不打 UPDATE（UPDATE 本身不调用函数）
        long p3 = newPlan("'reconcile_order_payment'", BASE_PARAMS, "'{\"paid\":true}'");
        String[][] bad = {
                {"嵌套形状（深度≥2）", q("{\"order_id\":1,\"amount\":\"1.00\",\"currency\":\"CNY\",\"x\":{\"y\":1}}")},
                {"非零却归一到 0.0000", q("{\"order_id\":1,\"amount\":0.000001,\"currency\":\"CNY\"}")},
                {"币种不是 ISO 4217 三字母", q("{\"order_id\":1,\"amount\":\"1.00\",\"currency\":\"cny2\"}")},
                {"顶层不是 JSON 对象", q("\"[1,2]\"")},
        };
        for (String[] b : bad) {
            assertThat(errorOfRoot("UPDATE mall.ops_repair_plan SET params=" + b[1] + " WHERE id=" + p3)).isNull();
            String e = errorOfRoot("SELECT mall." + FUNC + "(" + p3 + ", 1)");
            assertThat(e).as("%s ⇒ 必须当场拒（⛔ 静默压平/静默归零）", b[0])
                    .contains("/45000:").contains("digest：");
        }
        assertThat(errorOfRoot("UPDATE mall.ops_repair_plan SET params=" + BASE_PARAMS + " WHERE id=" + p3)).isNull();
        assertThat(digestOf(p3)).as("阳性对照：合法形状照样算得出 64 位摘要").hasSize(64);
        assertThat(errorOfRoot("SELECT mall." + FUNC + "(98765432, 1)"))
                .as("计划行不存在必须 fail-loud（SHA2(NULL) 会把「摘要 IS NULL」这道门永久开着）")
                .contains("/45000:").contains("digest：");
    }

    @Test
    void digestIsCallableInsideRealUpdateAndEqualsBothSidesOfApproval() throws Exception {
        // 先量 binlog 三项现值，再验证函数在真实写入语句里调得动（不能凭「函数能建出来」就算可用）
        Map<String, String> vars = new LinkedHashMap<>();
        for (String v : List.of("log_bin", "binlog_format", "log_bin_trust_function_creators")) {
            vars.put(v, scalar("SHOW VARIABLES LIKE '" + v + "'") + "");
        }
        System.out.println("[F-binlog-容器] " + vars);
        assertThat(scalar("SELECT VARIABLE_VALUE FROM performance_schema.global_variables"
                + " WHERE VARIABLE_NAME='binlog_format'")).as("镜像侧 binlog_format").isEqualTo("ROW");
        assertThat(scalar("SELECT VARIABLE_VALUE FROM performance_schema.global_variables"
                + " WHERE VARIABLE_NAME='log_bin'")).isEqualTo("ON");
        assertThat(scalar("SELECT VARIABLE_VALUE FROM performance_schema.global_variables"
                + " WHERE VARIABLE_NAME='log_bin_trust_function_creators'")).as("镜像侧 trust 现值")
                .isEqualTo("OFF");

        long plan = newPlan("'reconcile_order_payment'",
                "'{\"order_id\":22,\"amount\":\"1.00\",\"currency\":\"CNY\"}'", "'{}'");
        String err = errorOfRoot("UPDATE mall.ops_repair_plan SET approved_command_digest"
                + " = mall." + FUNC + "(id, 1) WHERE id=" + plan + " AND approved_command_digest IS NULL");
        assertThat(err).as("ROW binlog + trust=OFF 下，写入语句内调非 DETERMINISTIC 函数跑得动（错误码 0）").isNull();
        assertThat(planCol(plan, "`approved_command_digest`")).isEqualTo(digestOf(plan));

        // 批准侧与核验侧共用同一枚函数 ⇒ 逐字节相等（不允许在 Java 侧另写一套实现）
        long p2 = newPlan("'reconcile_order_payment'",
                "'{\"order_id\":23,\"amount\":\"2.50\",\"currency\":\"CNY\"}'", "'{\"paid\":true}'");
        pushPlanToAwaitingApproval(p2);
        assertThat(approve(p2, 1, "human:ops").get("result_code")).isEqualTo("APPROVED");
        String fromApprove = planCol(p2, "`approved_command_digest`");
        assertThat(digestOf(p2)).as("执行前核验重算 ⇒ 与批准时逐字节相等").isEqualTo(fromApprove);
        assertThat(fromApprove).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(planCol(p2, "IF(`approved_command_digest`=mall." + FUNC + "(id, 1),1,0)"))
                .as("库内自比同样为 1").isEqualTo("1");
    }

    // ------------------------------------------------------------------
    // G 族：逐过程事务边界表（6 过程 + 1 函数 × 定义者 / 无事务控制 / 调用方回滚可见性）
    // ------------------------------------------------------------------

    @Test
    void perRoutineTransactionBoundaryTable() throws Exception {
        System.out.println("[G] 对象 | 定义者|安全|类型 | 体内事务控制语句(剥注释后) | 调用方回滚可见性(实测)");
        long plan = newPlan("'reconcile_order_payment'", "'{\"order_id\":31}'", "'{}'");
        long plan2 = newPlan("'reconcile_order_payment'", "'{\"order_id\":32}'", "'{}'");
        pushPlanToAwaitingApproval(plan2);
        long runA = newRun();
        assertThat(lifecycle(runA, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        long runB = newRun();
        long runC = newRun();
        assertThat(lifecycle(runC, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        long exec = newExecution(plan, 31L);

        // 七行：定义者三条 + 回滚可见性逐枚实测（不允许拿「看起来同形制」推定任何一行）
        txnBoundaryRow("ops_lock_execution_auth", "只读锁行", false,
                MYSQL.getUsername(), MYSQL.getPassword(),
                c -> rowWorldOn(c, exec, plan),
                c -> callOn(c, "ops_lock_execution_auth", q1(exec), q1(plan), "1", "31", "0"),
                "auth_code", "AUTH_OK");
        txnBoundaryRow("ops_plan_transition", "1→2 迁移", true,
                "ops_writer_admin", writerAdminPwd,
                c -> planWorldOn(c, plan),
                c -> callOn(c, "ops_plan_transition", q1(plan), "1", "2", q("human:ops"), q("g")),
                "result_code", "TRANSITIONED");
        txnBoundaryRow("ops_approve_plan", "批准四列一原子", true,
                "ops_writer_admin", writerAdminPwd,
                c -> planWorldOn(c, plan2),
                c -> callOn(c, "ops_approve_plan", q1(plan2), "1", q("human:ops"), "1"),
                "result_code", "APPROVED");
        txnBoundaryRow("ops_event_append", "普通事件 +1 序号", true,
                "ops_writer", writerPwd,
                c -> runWorldOn(c, runA),
                c -> callOn(c, "ops_event_append", q1(runA), q("worker-A"), "1", q("g.message"),
                        q("agent"), "NULL", "'{}'"), "result_code", "APPENDED");
        txnBoundaryRow("ops_run_lifecycle", "op=1 领取", true,
                "ops_writer", writerPwd,
                c -> runWorldOn(c, runB),
                c -> callOn(c, "ops_run_lifecycle", lc(runB, 1, "worker-B", 600, 0, null, null)),
                "result_code", "CLAIMED");
        txnBoundaryRow("ops_budget_apply", "op=1 预留", true,
                "ops_writer", writerPwd,
                c -> runWorldOn(c, runC),
                c -> callOn(c, "ops_budget_apply", ba(runC, 1, 1, q("R-" + runC + "-g"), "0.1000", "pt-v1", "fx-v1")),
                "result_code", "RESERVED");
        // 🔴 2026-10-26 补测：三枚受控入口（证据 / 草稿 / 检测）此前只登记进 SQL 与调用方、没进本表 ⇒ 逐枚补上，
        // 对象清单随之 7 过程 + 1 函数 → 10 过程 + 1 函数（原数据库设计 03 §5.1）。⛔ 不拿前七行"同形制"推定。
        long runD = newRun();
        assertThat(lifecycle(runD, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        long runE = newRun();
        assertThat(lifecycle(runE, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String evRef = "ev-" + SEED.incrementAndGet();
        txnBoundaryRow("ops_run_append_evidence", "诊断期证据写入", true,
                "ops_writer", writerPwd,
                c -> evidenceStateOn(c, runD),
                c -> appendEvidence(c, runD, evRef),
                "result_code", "APPENDED");
        txnBoundaryRow("ops_run_draft_plan", "诊断期草稿落 PLAN_READY", true,
                "ops_writer", writerPwd,
                c -> planStateForRunOn(c, runE),
                c -> draftPlan(c, runE),
                "result_code", "DRAFTED");
        functionRow();
    }

    /**
     * 三枚补登记例程的**提交腿 + 行锁存续**（G 族补齐）：边界表那七行只证「回滚带走」，
     * 一张合格的边界表还得证「提交后一起可见」与「调用方没结束 ⇒ 别人拿不到同一行锁」。
     */
    @Test
    void newRoutinesCommitLegAndRunRowLocks() throws Exception {
        // ① 提交腿：证据 / 草稿 / 检测各一发，回滚干净 + 提交一起可见
        long runA = newRun();
        assertThat(lifecycle(runA, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        int s = SEED.incrementAndGet();
        rollbackRemovesAndCommitApplies("ops_run_append_evidence", "ops_writer", writerPwd,
                c -> evidenceStateOn(c, runA),
                c -> appendEvidence(c, runA, "evc-" + s),
                "APPENDED");

        long runB = newRun();
        assertThat(lifecycle(runB, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        rollbackRemovesAndCommitApplies("ops_run_draft_plan", "ops_writer", writerPwd,
                c -> planStateForRunOn(c, runB),
                c -> draftPlan(c, runB),
                "DRAFTED");

        // ② 行锁存续（三条验收之③）：这两枚对 run 行 `SELECT … FOR UPDATE`，
        //    调用方事务不结束 ⇒ 另一连接取同一行的冲突锁必须等（1205）；提交/回滚后必须放得开。
        assertRunRowLockHeldUntilCallerEnds("ops_run_append_evidence",
                "ops_writer", writerPwd, (c, run) -> appendEvidence(c, run, "evl-" + run));
        assertRunRowLockHeldUntilCallerEnds("ops_run_draft_plan",
                "ops_writer", writerPwd, (c, run) -> draftPlan(c, run));
    }

    /**
     * 检测器那一行单列成法：{@code ops_writer} 对 {@code ops_incident}/{@code ops_incident_evidence}
     * **只有列级 INSERT，没有任何 SELECT**（M1 的权限定界）⇒ 网格表里那套「同连接读得到」在这里结构性不可用。
     * 改用过程自身的返回列证明「真写了」（{@code evidence_inserted=1}），再用另一连接证「未提交不可见 / 回滚一起消失 /
     * 提交一起可见」——三条验收与事务边界同样逐条有读数，⛔ 不拿前七行推定。
     */
    @Test
    void detectUpsertIsAtomicAndInvisibleUntilCommit() throws Exception {
        String routine = "ops_detect_upsert_incident";
        assertThat(scalar("SELECT CONCAT(DEFINER,'|',SECURITY_TYPE,'|',ROUTINE_TYPE)"
                + " FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_NAME=" + q(routine)))
                .as("%s 的定义者与安全形态（三条验收之①）", routine).isEqualTo("ops_definer@%|DEFINER|PROCEDURE");
        String body = scalar("SELECT ROUTINE_DEFINITION FROM information_schema.ROUTINES"
                + " WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_NAME=" + q(routine));
        assertThat(body).as("%s 的定义读得回来", routine).isNotNull();
        assertThat(reHits(TXN_STMT, stripComments(body)))
                .as("%s 体内事务控制语句枚数（三条验收之②）", routine).isEmpty();

        String fp = "fp-d-" + SEED.incrementAndGet();
        String before = detectStateOn(null, fp);
        try (Connection c = as("ops_writer", writerPwd)) {
            c.setAutoCommit(false);
            Map<String, String> r = detectUpsert(c, fp, "evd");
            assertThat(r.get("result_code")).as("事务内那一发必须真做成（否则后面的回滚断言恒真）").isEqualTo("UPSERTED");
            assertThat(r.get("evidence_inserted")).as("过程自己回报「真插了 1 条证据」= 写入证词").isEqualTo("1");
            assertThat(detectStateOn(null, fp)).as("未提交 ⇒ 另一连接读不到 incident/证据").isEqualTo(before);
            c.rollback();
        }
        assertThat(detectStateOn(null, fp)).as("调用方回滚 ⇒ incident 与证据一起消失（三条验收之③）").isEqualTo(before);
        try (Connection c = as("ops_writer", writerPwd)) {
            c.setAutoCommit(false);
            assertThat(detectUpsert(c, fp, "evd").get("result_code")).isEqualTo("UPSERTED");
            c.commit();
        }
        assertThat(detectStateOn(null, fp)).as("调用方提交 ⇒ incident + 证据一起可见（无半提交）").isNotEqualTo(before);
    }

    /** 三枚例程的调用探针（边界表、提交腿、行锁三处共用，避免各写一份参数）。 */
    private static Map<String, String> appendEvidence(Connection c, long run, String ref) throws SQLException {
        return callOn(c, "ops_run_append_evidence", q1(run), q("worker-A"), "1", "1", q(ref),
                "'{\"probe\":true}'", q("agent"));
    }

    private static Map<String, String> draftPlan(Connection c, long run) throws SQLException {
        return callOn(c, "ops_run_draft_plan", q1(run), q("worker-A"), "1", q("reconcile_order_payment"),
                "'[]'", "'{\"order_id\":1}'", "2", q("L1"), q("补登记批的边界探针"));
    }

    private static Map<String, String> detectUpsert(Connection c, String fingerprint, String ref) throws SQLException {
        int n = Math.abs(fingerprint.hashCode() % 100000);
        return callOn(c, "ops_detect_upsert_incident", q("INC-20261026-G" + n), q(fingerprint),
                q("PAY_ORDER_MISMATCH"), "2", "1", q("SN" + n), q("补登记批的边界探针"),
                "'[{\"source_type\":1,\"reference_id\":\"" + ref + "\",\"payload\":{\"k\":1}}]'");
    }

    /** 行锁存续：调用方事务内 CALL（过程对 run 行加 X 锁）⇒ 另一连接 FOR UPDATE 必等 1205；提交后放得开。 */
    @FunctionalInterface
    private interface RunProbe {
        Map<String, String> run(Connection c, long run) throws Exception;
    }

    private static void assertRunRowLockHeldUntilCallerEnds(String routine, String user, String pwd, RunProbe probe)
            throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code"))
                .as("%s：前置 claim", routine).isEqualTo("CLAIMED");
        try (Connection caller = as(user, pwd)) {
            caller.setAutoCommit(false);
            Map<String, String> r = probe.run(caller, run);
            assertThat(r.get("result_code")).as("%s：事务内那一发必须真做成（否则锁断言恒真）", routine)
                    .isIn("APPENDED", "DRAFTED");
            String err = null;
            long waited;
            long t0 = System.currentTimeMillis();
            try (Connection other = root(); Statement st = other.createStatement()) {
                st.execute("SET SESSION innodb_lock_wait_timeout = 2");
                try (ResultSet rs = st.executeQuery("SELECT id FROM mall.ops_diagnosis_run WHERE id=" + run + " FOR UPDATE")) {
                    rs.next();
                } catch (SQLException e) {
                    err = e.getErrorCode() + ":" + e.getMessage();
                }
            }
            waited = System.currentTimeMillis() - t0;
            assertThat(err).as("%s：调用方未结束 ⇒ 另一连接取同一 run 行的冲突锁必须等（1205）", routine)
                    .isNotNull().contains("1205");
            assertThat(waited).as("%s：确实等过（没等=没锁=判据恒真）：实测 %d ms", routine, waited)
                    .isGreaterThan(1500L);
            caller.commit();
        }
        try (Connection other = root(); Statement st = other.createStatement()) {
            st.execute("SET SESSION innodb_lock_wait_timeout = 5");
            try (ResultSet rs = st.executeQuery("SELECT id FROM mall.ops_diagnosis_run WHERE id=" + run + " FOR UPDATE")) {
                assertThat(rs.next()).as("%s：提交之后锁已释放 ⇒ 另一连接拿得到", routine).isTrue();
            }
            st.execute("ROLLBACK");
        }
    }

    /** 证据面读数：run 所属 incident 的证据行数 + 主键和（回滚/提交都靠它比整体，不只看行数）。 */
    private static String evidenceStateOn(Connection c, long runId) throws SQLException {
        return scalarOn(c, "SELECT CONCAT(COUNT(*),'|',COALESCE(SUM(e.id),0)) FROM mall.ops_incident_evidence e"
                + " JOIN mall.ops_diagnosis_run r ON r.incident_id = e.incident_id WHERE r.id=" + runId);
    }

    /** 计划面读数：run 所属 incident 的计划行数 + 主键和。 */
    private static String planStateForRunOn(Connection c, long runId) throws SQLException {
        return scalarOn(c, "SELECT CONCAT(COUNT(*),'|',COALESCE(SUM(p.id),0)) FROM mall.ops_repair_plan p"
                + " JOIN mall.ops_diagnosis_run r ON r.incident_id = p.incident_id WHERE r.id=" + runId);
    }

    /** 检测面读数：该指纹的 incident 行数 + 其名下证据主键和（同指纹归并也是判据的一部分）。 */
    private static String detectStateOn(Connection c, String fingerprint) throws SQLException {
        return scalarOn(c, "SELECT CONCAT((SELECT COUNT(*) FROM mall.ops_incident WHERE fingerprint=" + q(fingerprint)
                + "),'|',COALESCE((SELECT SUM(e.id) FROM mall.ops_incident_evidence e"
                + " JOIN mall.ops_incident i ON i.id = e.incident_id WHERE i.fingerprint=" + q(fingerprint) + "),0))");
    }
    /** 通用读数通道：{@code c==null} ⇒ 另开一条连接（另一会话的可见性），否则用调用方那条（自己未提交的写可见）。 */
    private static String scalarOn(Connection c, String sql) throws SQLException {
        if (c == null) {
            try (Connection r = root()) {
                return scalarOn(r, sql);
            }
        }
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static String runStateOn(Connection c, long runId) throws SQLException {
        return scalarOn(c, "SELECT CONCAT_WS('#',`status`,IFNULL(`worker_owner`,'N'),"
                + "IFNULL(`lease_until`,'N'),`fence`,`last_event_seq`,`budget_limit`,`budget_reserved`,"
                + "`budget_settled`,`budget_overrun`,IFNULL(`finished_at`,'N'),IFNULL(`heartbeat_at`,'N'),"
                + "IFNULL(`agents`,'N'),IFNULL(`messages`,'N'),IFNULL(`step_trace`,'N'),"
                + "IFNULL(`diagnosis`,'N')) FROM mall.ops_diagnosis_run WHERE id=" + runId);
    }

    private static String eventStateOn(Connection c, long runId) throws SQLException {
        return scalarOn(c, "SELECT CONCAT(COUNT(*),'|',COALESCE(GROUP_CONCAT(CONCAT(seq,':',event_type,':',event_class)"
                + " ORDER BY seq),'')) FROM mall.ops_diagnosis_event WHERE run_id=" + runId);
    }

    /** run 的全部可观测面：run 行 + 事件流 + 以 run 为键的审计行（回滚验证要比的是这个整体，不能只比一列）。 */
    private static String runWorldOn(Connection c, long runId) throws SQLException {
        return runStateOn(c, runId) + "@EVENT=" + eventStateOn(c, runId)
                + "@AUDIT=" + scalarOn(c, "SELECT CONCAT(COUNT(*),'|',COALESCE(SUM(id),0))"
                + " FROM mall.ops_audit_event WHERE event_key LIKE " + q("run:" + runId + ":%"));
    }

    private static String planStateOn(Connection c, long planId) throws SQLException {
        return scalarOn(c, "SELECT CONCAT_WS('#',`status`,IFNULL(`approved_by`,'N'),IFNULL(`approved_at`,'N'),"
                + "IFNULL(`approved_command_digest`,'N'),`approval_eligible`,`version`) "
                + "FROM mall.ops_repair_plan WHERE id=" + planId);
    }

    private static String planWorldOn(Connection c, long planId) throws SQLException {
        return "PLAN=" + planStateOn(c, planId) + "@AUDIT=" + scalarOn(c,
                "SELECT CONCAT(COUNT(*),'|',COALESCE(SUM(id),0)) FROM mall.ops_audit_event"
                        + " WHERE event_key LIKE " + q("plan:" + planId + ":%"));
    }

    private static String rowWorldOn(Connection c, long execId, long planId) throws SQLException {
        return "EXEC=" + rowFingerprintOn(c, "ops_repair_execution", execId)
                + "@PLAN=" + planStateOn(c, planId);
    }

    private static String rowFingerprintOn(Connection c0, String table, long id) throws SQLException {
        if (c0 == null) {
            try (Connection r = root()) {
                return rowFingerprintOn(r, table, id);
            }
        }
        final Connection c = c0;
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM mall." + table + " WHERE id=?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return "<NO-ROW>";
                }
                ResultSetMetaData md = rs.getMetaData();
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    sb.append(md.getColumnName(i)).append('=').append(rs.getString(i)).append(';');
                }
                return sb.toString();
            }
        }
    }

    /**
     * 事务边界表的一行：定义者三条 + 调用方回滚可见性，逐行当场实测（不允许拿「看起来同形制」推定）。
     *
     * <p>过程码的列名逐枚不同：{@code ops_lock_execution_auth} 返回 {@code auth_code}，其余六枚返回
     * {@code result_code}（各过程结果集的固定形状）。拿错列名时 {@code map.get} 得 null，
     * 看着像「过程没做成」，实际是提取代码坏了。
     */
    private static void txnBoundaryRow(String routine, String label, boolean writes, String user, String pwd,
                            StateRead fp, CallProbe probe, String codeKey, String expectedCode) throws Exception {
        String definer = scalar("SELECT CONCAT(DEFINER,'|',SECURITY_TYPE,'|',ROUTINE_TYPE)"
                + " FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_NAME=" + q(routine));
        assertThat(definer).as("%s 的定义者与安全形态（三条验收之①：专用定义者 + SQL SECURITY DEFINER）", routine)
                .isEqualTo("ops_definer@%|DEFINER|PROCEDURE");
        String body = scalar("SELECT ROUTINE_DEFINITION FROM information_schema.ROUTINES"
                + " WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_NAME=" + q(routine));
        assertThat(body).as("%s 的定义读得回来", routine).isNotNull();
        assertThat(reHits(TXN_STMT, stripComments(body)))
                .as("%s 体内事务控制语句枚数（三条验收之②：全部写入与行锁由调用方事务承载）", routine).isEmpty();

        String before = fp.read(null);
        try (Connection c = as(user, pwd)) {
            c.setAutoCommit(false);
            Map<String, String> r = probe.run(c);
            assertThat(r.get(codeKey)).as("%s：事务内那一发的过程码（列名=%s）", label, codeKey)
                    .isEqualTo(expectedCode);
            String inside = fp.read(c);
            if (writes) {
                assertThat(inside).as("%s：事务内自己读得到（写了）", label).isNotEqualTo(before);
                assertThat(fp.read(null)).as("%s：另一连接此刻还读不到（真的没提交）", label).isEqualTo(before);
            } else {
                assertThat(inside).as("%s：只读过程 ⇒ 逐列指纹一字未改", label).isEqualTo(before);
            }
            c.rollback();
            assertThat(fp.read(null))
                    .as("%s：调用方回滚 ⇒ 该过程写的一切一起消失（三条验收之③ / 卡 ⑮）", label).isEqualTo(before);
        }
        System.out.println("[G] " + label + " | " + definer + " | 体内事务控制=0 | 回滚可见性="
                + (writes ? "写过且随调用方回滚整体消失" : "未写过（只读）"));
    }

    /** 函数那一行：函数自身不写任何东西，「回滚可见性」测的是「调用方 UPDATE + 函数」这一发整体。 */
    private static void functionRow() throws Exception {
        String definer = scalar("SELECT CONCAT(DEFINER,'|',SECURITY_TYPE,'|',ROUTINE_TYPE)"
                + " FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_NAME=" + q(FUNC));
        assertThat(definer).as("函数的定义者与安全形态").isEqualTo("ops_definer@%|DEFINER|FUNCTION");
        String body = scalar("SELECT ROUTINE_DEFINITION FROM information_schema.ROUTINES"
                + " WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_NAME=" + q(FUNC));
        assertThat(body).as("函数定义读得回来").isNotNull();
        assertThat(reHits(TXN_STMT, stripComments(body))).as("函数体内事务控制语句").isEmpty();
        // 「NOT DETERMINISTIC」不能从 SHOW CREATE 的正文里找：MySQL 8.0.46 只把 DETERMINISTIC 打进正文，
        // 非确定性是默认值、原文不回显（在正文里找会误报「对象有问题」，对象本身是对的）。
        // 正确取法 = information_schema.ROUTINES 的两个属性列（与 SHOW CREATE 的 Deterministic 列同源）。
        assertThat(scalar("SELECT CONCAT(SQL_DATA_ACCESS,'|',IS_DETERMINISTIC) FROM information_schema.ROUTINES"
                + " WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_NAME=" + q(FUNC)))
                .as("函数声明两条硬属性（§5.2-4）：READS SQL DATA + 非确定性")
                .isEqualTo("READS SQL DATA|NO");
        assertThat(showCreate("FUNCTION", FUNC).text)
                .as("READS SQL DATA 在 SHOW CREATE 正文里同样在位（与上一行两法交叉）")
                .contains("READS SQL DATA");
        assertThat(reHits(WRITE_STMT, stripBodyStrings(stripComments(body))))
                .as("函数体剥掉注释与字符串字面量之后⛔ 不得剩任何写语句（§5.2-4「函数无写副作用」）").isEmpty();
        // 扫描正则的正向对照：同一条正则打在 ops_event_append 上必须命中（否则「函数零命中」可能只是空匹配）
        String appendBody = scalar("SELECT ROUTINE_DEFINITION FROM information_schema.ROUTINES"
                + " WHERE ROUTINE_SCHEMA='mall' AND ROUTINE_NAME='ops_event_append'");
        assertThat(reHits(WRITE_STMT, stripBodyStrings(stripComments(appendBody))))
                .as("扫描正则的阳性对照：过程里有 INSERT ⇒ 必须命中").isNotEmpty();

        long p = newPlan("'reconcile_order_payment'", "'{\"order_id\":33}'", "'{}'");
        String before = planStateOn(null, p);
        try (Connection c = root()) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("UPDATE mall.ops_repair_plan SET approved_command_digest = mall." + FUNC
                        + "(id, 1) WHERE id=" + p);
            }
            assertThat(planStateOn(c, p)).as("函数参与的 UPDATE 在事务内可见（阳性对照）").isNotEqualTo(before);
            c.rollback();
        }
        assertThat(planStateOn(null, p)).as("调用方回滚 ⇒ 函数参与写的那一列也一起回到 NULL").isEqualTo(before);
        System.out.println("[G] " + FUNC + " | " + definer + " | 体内事务控制=0 + 无写语句 | 回滚可见性="
                + "函数自身不写；调用方回滚带走它参与写的那一列");
    }

    /**
     * 在册例程每枚都要有「被调用过」的读数：{@code SHOW CREATE} 读得回来不等于对象可用 ——
     * 曾出现「脚本执行成功、对象都建得出，但一发都调不动」的形态。
     *
     * <p>本用例刻意自包含（在册对象各自发一发调用，不依赖其它测试方法的执行顺序、
     * 不统计别的用例留下的调用次数），因为「顺序凑出来的覆盖」在 JUnit 5 里不可复现。
     * 同时把在册清单本身钉死为 7 过程 + 1 函数：多了说明有人往库里塞了额外对象，少了说明脚本没建全。
     */
    @Test
    void everyListedRoutineHasOneCallReading() throws Exception {
        assertThat(scalar("SELECT GROUP_CONCAT(CONCAT(ROUTINE_TYPE,'=',c) ORDER BY ROUTINE_TYPE)"
                + " FROM (SELECT ROUTINE_TYPE, COUNT(*) c FROM information_schema.ROUTINES"
                + " WHERE ROUTINE_SCHEMA='mall' GROUP BY ROUTINE_TYPE) t"))
                .as("在册对象计数口径（03 §5.1 前言：10 过程 + 1 函数；2026-10-26 补登记证据/草稿/检测三枚）")
                .isEqualTo("FUNCTION=1,PROCEDURE=10");

        Map<String, String> readings = new LinkedHashMap<>();
        long run = newRun();
        readings.put("ops_run_lifecycle", lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code"));
        readings.put("ops_event_append", append(run, "worker-A", 1, "inventory.call", q("{}")).get("result_code"));
        readings.put("ops_budget_apply", budget(run, 1, 1, q("R-INV-" + run), "0.0500", "pt-v1", "fx-v1")
                .get("result_code"));
        long plan = newPlan("'reconcile_order_payment'", "'{\"order_id\":41}'", "'{}'");
        readings.put("ops_plan_transition", transition(plan, 1, 2, "human:ops", "inventory").get("result_code"));
        Map<String, String> t23 = transition(plan, 2, 3, "human:ops", "submit");
        assertThat(t23.get("approval_eligible")).as("2→3 那一步把资格位发出来（下面批准的前置）").isEqualTo("1");
        readings.put("ops_approve_plan", approve(plan, 1, "human:ops").get("result_code"));
        long exec = newExecution(plan, 41L);
        try (Connection c = as(MYSQL.getUsername(), MYSQL.getPassword())) {
            readings.put("ops_lock_execution_auth", callOn(c, "ops_lock_execution_auth",
                    q1(exec), q1(plan), "1", "41", "0").get("auth_code"));
        }
        readings.put("ops_request_cancel", cancel(run, "human:it-d104-5").get("result_code"));
        readings.put(FUNC, digestOf(plan));

        for (Map.Entry<String, String> e : readings.entrySet()) {
            System.out.println("[在册调用读数] " + e.getKey() + " => " + trim(e.getValue(), 80));
            assertThat(e.getValue()).as("%s 必须真被调用过并回得读数（⛔ null/空 = 那枚对象没调到）",
                    e.getKey()).isNotNull().isNotEmpty();
        }
        assertThat(readings.keySet()).as("八枚在册对象逐枚有读数，⛔ 少一枚就是没覆盖").hasSize(8);
        assertThat(readings.get("ops_request_cancel")).as("MO-D104-5：在册第八枚也真发过一发（2 RUNNING ⇒ 只递位不写终态）")
                .isEqualTo("CANCEL_REQUESTED");
        assertThat(readings.get("ops_run_lifecycle")).isEqualTo("CLAIMED");
        assertThat(readings.get("ops_event_append")).isEqualTo("APPENDED");
        assertThat(readings.get("ops_budget_apply")).isEqualTo("RESERVED");
        assertThat(readings.get("ops_plan_transition")).isEqualTo("TRANSITIONED");
        assertThat(readings.get("ops_approve_plan")).isEqualTo("APPROVED");
        assertThat(readings.get("ops_lock_execution_auth")).isEqualTo("AUTH_OK");
        assertThat(readings.get(FUNC)).as("摘要函数一发 = 64 位十六进制").matches("[0-9a-f]{64}");
    }

    // ------------------------------------------------------------------
    // ops_request_cancel：活动态取消的唯一入口（四个用例）。
    // 账号一律走真实账号（ops_writer_admin 持有该过程的 EXECUTE、ops_writer/ops_reader 没有）；
    // 用 root 调用会掩盖授权面差异，读不出任何东西。
    // ------------------------------------------------------------------

    /** 以 ops_writer_admin 真账号发一发取消请求（actor 是人工轨道的可信身份，不由请求体自报）。 */
    private static Map<String, String> cancel(long runId, String actor) throws SQLException {
        try (Connection c = as("ops_writer_admin", writerAdminPwd)) {
            return call(c, "ops_request_cancel", q1(runId), q(actor));
        }
    }

    /** 直接查库验证（不能只信过程返回码 —— 返回码是过程自己算的，库里的事件/水位/终态才是被改的东西）。 */
    private static long runColumn(long runId, String column) {
        return scalarLong("SELECT `" + column + "` FROM mall.ops_diagnosis_run WHERE id = " + runId);
    }

    private static long eventRowsOf(long runId) {
        return scalarLong("SELECT COUNT(*) FROM mall.ops_diagnosis_event WHERE run_id = " + runId);
    }

    private static String eventTypesOf(long runId) {
        return scalar("SELECT GROUP_CONCAT(event_type ORDER BY seq) FROM mall.ops_diagnosis_event"
                + " WHERE run_id = " + runId);
    }

    @Test
    @DisplayName("D104-5 ①：QUEUED 且从未被领取 ⇒ 同事务当场收敛到 CANCELLED(7)；重复调被终态门挡回且零写")
    void cancelOnUnclaimedRunConvergesToCancelledInOneCall() throws Exception {
        long run = newRun();
        Map<String, String> r = cancel(run, "admin:it-d104-5");
        assertThat(r.get("result_code")).as("无人认领 ⇒ 本口当场收敛（⛔ 只写 6 会留下谁也收不了口的死档：op=3 第一道门就是 v_lease IS NULL）")
                .isEqualTo("CANCELLED_UNSTARTED");
        assertThat(r.get("status_name")).as("返回的终态名").isEqualTo("CANCELLED");
        assertThat(r.get("event_rows")).as("写侧行数 = 两条事件 + 一条审计 = 3").isEqualTo("3");
        assertThat(runColumn(run, "status")).as("库侧现证 status=7（⛔ 只信过程返回码）").isEqualTo(7L);
        assertThat(runColumn(run, "last_event_seq")).as("序号水位与两条事件同事务前移到 2").isEqualTo(2L);
        assertThat(scalar("SELECT CONCAT(`finished_at` IS NOT NULL) FROM mall.ops_diagnosis_run WHERE id = " + run))
                .as("终态盖 finished_at（与 op=4 同形制）").isEqualTo("1");
        assertThat(eventTypesOf(run)).as("两条事件按序落库").isEqualTo("run_cancelling,run_cancelled");
        assertThat(scalarLong("SELECT COUNT(*) FROM mall.ops_audit_event WHERE event_key = 'run:" + run + ":cancel:1'"))
                .as("审计恰好一条（event_key 自带来源态 ⇒ 重复调既不撞键也不多写）").isEqualTo(1L);

        Map<String, String> again = cancel(run, "admin:it-d104-5");
        assertThat(again.get("result_code")).as("第二次落在终态门上 ⇒ 拒").isEqualTo("REFUSED_TERMINAL");
        assertThat(again.get("event_rows")).as("挡回那一发零写").isEqualTo("0");
        assertThat(eventRowsOf(run)).as("事件表仍 2 行（阳性对照：上一条刚读到两条）").isEqualTo(2L);
    }

    @Test
    @DisplayName("D104-5 ②：RUNNING ⇒ 只递取消位到 CANCELLING(6)，重复调零写幂等，终态仍由持租约的 worker 走 op=4 的 6→7")
    void cancelOnRunningRunLeavesTheConvergenceToTheWorker() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0).get("result_code")).as("前置：worker 先领取（status 2、fence 1）")
                .isEqualTo("CLAIMED");
        Map<String, String> r = cancel(run, "admin:it-d104-5");
        assertThat(r.get("result_code")).as("在途 ⇒ 只递位").isEqualTo("CANCEL_REQUESTED");
        assertThat(r.get("status_name")).as("本口⛔ 替 worker 写终态").isEqualTo("CANCELLING");
        assertThat(runColumn(run, "status")).as("库侧现证 status=6").isEqualTo(6L);
        assertThat(runColumn(run, "fence")).as("取消请求不动 fence（递增只发生在领取与夺权）").isEqualTo(1L);
        assertThat(eventTypesOf(run)).as("admin 那一跳留下 run_cancelling").isEqualTo("run_cancelling");

        Map<String, String> dup = cancel(run, "admin:it-d104-5");
        assertThat(dup.get("result_code")).as("已在 6 ⇒ 幂等零写").isEqualTo("ALREADY_CANCELLING");
        assertThat(dup.get("event_rows")).as("幂等那一发写侧零行").isEqualTo("0");
        assertThat(eventRowsOf(run)).as("重复请求不产生第二条事件（阳性对照：上一条刚读到 1 行）").isEqualTo(1L);

        Map<String, String> done = lifecycle(run, 4, "worker-A", 600, 1, 7, null);
        assertThat(done.get("result_code")).as("worker 那半套：6→7 仍归 ops_run_lifecycle(op=4)").isEqualTo("FINISHED");
        assertThat(runColumn(run, "status")).as("收敛后库侧 status=7").isEqualTo(7L);
        assertThat(eventTypesOf(run)).as("递位与收敛各留一条事件，序号连续不重号").isEqualTo("run_cancelling,run_cancelled");
    }

    @Test
    @DisplayName("D104-5 ③：非活动态被拒（DONE=3 ⇒ REFUSED_TERMINAL 零写、状态分毫未动）+ 查无此单 NO_SUCH_RUN")
    void cancelRejectsTerminalRunsAndMissingRuns() throws Exception {
        long run = newRun();
        try (Connection c = root(); Statement st = c.createStatement()) {
            st.executeUpdate("UPDATE mall.ops_diagnosis_run SET `status` = 3 WHERE id = " + run);
        }
        assertThat(runColumn(run, "status")).as("前置：root 把行钉成 DONE(3)").isEqualTo(3L);
        Map<String, String> r = cancel(run, "admin:it-d104-5");
        assertThat(r.get("result_code")).as("终态 ⇒ 拒").isEqualTo("REFUSED_TERMINAL");
        assertThat(r.get("affected_rows")).as("拒那一发零写").isEqualTo("0");
        assertThat(runColumn(run, "status")).as("⛔ 取消口覆盖终态：状态仍是 3").isEqualTo(3L);
        assertThat(eventRowsOf(run)).as("终态那一发连事件都没写（0 行）").isEqualTo(0L);

        Map<String, String> ghost = cancel(987654321L, "admin:it-d104-5");
        assertThat(ghost.get("result_code")).as("查无此单").isEqualTo("NO_SUCH_RUN");
        assertThat(ghost.get("affected_rows")).as("查无一发同样零写").isEqualTo("0");
    }

    @Test
    @DisplayName("D104-5 ④：EXECUTE 只在 admin 侧（ops_writer / ops_reader 各报 1370；阳性对照 = 同一发由 ops_writer_admin 打得通）")
    void cancelExecutePrivilegeSitsOnAdminAccountOnly() throws Exception {
        long run = newRun();
        assertThat(cancel(run, "admin:it-d104-5").get("result_code"))
                .as("阳性对照：G-86 那枚 GRANT 真落到 ops_writer_admin 身上").isEqualTo("CANCELLED_UNSTARTED");
        String byWriter = errorOfCall("ops_writer", writerPwd, "ops_request_cancel", q1(run), q("worker:no-right"));
        assertThat(byWriter).as("ops_writer ⛔ 没有 EXECUTE（R-66 撤过、G- 系列也没授）").contains("1370");
        String byReader = errorOfCall("ops_reader", readerPwd, "ops_request_cancel", q1(run), q("reader:no-right"));
        assertThat(byReader).as("ops_reader ⛔ 没有 EXECUTE（R-65 撤过）").contains("1370");
    }

    /** 写语句形状的正则（只认语句形态，不把 JSON_UNQUOTE / CEILING 这类函数名误算成写操作）。 */
    private static final Pattern WRITE_STMT = Pattern.compile(
            "(?i)\\b(INSERT\\s+INTO|UPDATE\\s+[\\w.]+\\s+SET|DELETE\\s+FROM|REPLACE\\s+INTO"
                    + "|DROP\\s+(TABLE|PROCEDURE|FUNCTION)|CREATE\\s+(TABLE|PROCEDURE|FUNCTION)"
                    + "|ALTER\\s+TABLE|TRUNCATE\\s+TABLE)\\b");

    /** 剥掉单引号字符串字面量（SIGNAL 的 MESSAGE_TEXT 里有中文与 SQL 字样，会污染写语句扫描）。 */
    private static String stripBodyStrings(String body) {
        return body.replaceAll("'(?:[^']|'')*'", "''");
    }

    // ------------------------------------------------------------------
    // 逐条「摘守卫」验证：临时削弱本容器内的过程定义、跑探针后按字节还原并以 sha256 回读核对。
    // 每条先证「守卫在位时被拒」，再证「守卫摘掉后放行」，最后证「还原后恢复拒绝」。
    // ------------------------------------------------------------------

    /** 摘掉 ops_event_append 的 owner 条件：冒名者写得进事件，证明「owner 不符必拒」这条断言真的依赖 owner 守卫。 */
    @Test
    void knifeRemovingOwnerConditionTakesTeeth() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        // 起点：三件套完好时，别人冒名写事件必须 0 行
        assertThat(append(run, "worker-EVE", 1, "x", "'{}'").get("result_code"))
                .isEqualTo("LEASE_NOT_HELD");
        mutateAndRestore("PROCEDURE", "ops_event_append", List.<String[]>of(
                new String[]{"NOT (v_owner <=> p_owner AND v_lease > NOW() AND v_fence <=> p_fence)",
                        "NOT (v_lease > NOW() AND v_fence <=> p_fence)"},
                new String[]{"AND `worker_owner` = p_owner AND `lease_until` > NOW()",
                        "AND `lease_until` > NOW()"}),
                () -> {
                    Map<String, String> r = append(run, "worker-EVE", 1, "forged", "'{}'");
                    assertThat(r.get("result_code"))
                            .as("刀一：只比 lease+fence ⇒ 冒名者写得进去（原断言「LEASE_NOT_HELD」这时必须红）")
                            .isEqualTo("APPENDED");
                });
        // 还原之后同一条调用回到被拒
        assertThat(append(run, "worker-EVE", 1, "x2", "'{}'").get("result_code"))
                .as("还原后 owner 条件重新生效").isEqualTo("LEASE_NOT_HELD");
    }

    /** 摘掉 ops_event_append 的租约条件：租约已过期的调用照样写得进，证明拒绝断言真的依赖租约校验。 */
    @Test
    void knifeRemovingLeaseConditionTakesTeeth() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 1, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        Thread.sleep(2000);
        assertThat(append(run, "worker-A", 1, "x", "'{}'").get("result_code"))
                .as("起点：租约已过期 ⇒ 拒").isEqualTo("LEASE_NOT_HELD");
        mutateAndRestore("PROCEDURE", "ops_event_append", List.<String[]>of(
                new String[]{"NOT (v_owner <=> p_owner AND v_lease > NOW() AND v_fence <=> p_fence)",
                        "NOT (v_owner <=> p_owner AND v_fence <=> p_fence)"},
                new String[]{"AND `worker_owner` = p_owner AND `lease_until` > NOW()",
                        "AND `worker_owner` = p_owner"}),
                () -> {
                    Map<String, String> r = append(run, "worker-A", 1, "stale-write", "'{}'");
                    assertThat(r.get("result_code"))
                            .as("刀二：不比租约 ⇒ 失权旧 worker 写得进去（原断言这时必须红）")
                            .isEqualTo("APPENDED");
                });
        assertThat(append(run, "worker-A", 1, "x2", "'{}'").get("result_code"))
                .as("还原后 lease 条件重新生效").isEqualTo("LEASE_NOT_HELD");
    }

    /** 摘掉 ops_approve_plan 的资格位校验：曾被驳回（资格位=0）的计划又被批准，证明「审批不可重开」真的依赖资格位。 */
    @Test
    void knifeRemovingEligibilityCheckTakesTeeth() throws Exception {
        long plan = newPlan("'reconcile_order_payment'", "'{\"order_id\":41}'", "'{}'");
        pushPlanToAwaitingApproval(plan);
        assertThat(transition(plan, 3, 11, "human:ops", "reject").get("result_code")).isEqualTo("TRANSITIONED");
        assertThat(errorOfRoot("UPDATE mall.ops_repair_plan SET `status`=3 WHERE id=" + plan)).isNull();
        assertThat(approve(plan, 1, "human:sneaky").get("result_code")).as("起点").isEqualTo("NOT_ELIGIBLE");
        mutateAndRestore("PROCEDURE", "ops_approve_plan", List.<String[]>of(
                new String[]{"AND `approved_command_digest` IS NULL AND `approval_eligible` = 1;",
                        "AND `approved_command_digest` IS NULL;"},
                new String[]{"ELSEIF v_elig <> 1 THEN", "ELSEIF FALSE THEN"}),
                () -> {
                    Map<String, String> r = approve(plan, 1, "human:sneaky");
                    assertThat(r.get("result_code"))
                            .as("刀三：资格位不再参与 ⇒ 曾被驳回的行被批准（原断言这时必须红）")
                            .isEqualTo("APPROVED");
                    assertThat(planCol(plan, "IF(`approved_command_digest` IS NULL,0,1)"))
                            .as("摘要真被写进去了（证明这发不是空转）").isEqualTo("1");
                });
        // 还原 ⇒ 重新拒（把那一行重新拨回待审态）
        assertThat(errorOfRoot("UPDATE mall.ops_repair_plan SET `status`=3, `approval_eligible`=0,"
                + " approved_command_digest=NULL, approved_by=NULL, approved_at=NULL WHERE id=" + plan)).isNull();
        assertThat(approve(plan, 1, "human:sneaky").get("result_code"))
                .as("还原后资格门重新生效").isEqualTo("NOT_ELIGIBLE");
    }

    /** 让 ops_run_lifecycle 的续租也把 fence +1：证明「fence 递增只发生在领取/夺权」这条断言真的在盯 fence 值。 */
    @Test
    void knifeBumpingFenceOnRenewTakesTeeth() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String f0 = runCol(run, "`fence`", "f");
        assertThat(lifecycle(run, 2, "worker-A", 900, Integer.parseInt(f0), null, null).get("result_code"))
                .isEqualTo("RENEWED");
        assertThat(runCol(run, "`fence`", "f")).as("起点：续租不动 fence").isEqualTo(f0);

        long run2 = newRun();
        assertThat(lifecycle(run2, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String g0 = runCol(run2, "`fence`", "f");
        mutateAndRestore("PROCEDURE", "ops_run_lifecycle", List.<String[]>of(
                new String[]{"SET `lease_until` = DATE_ADD(NOW(), INTERVAL p_lease_seconds SECOND), `heartbeat_at` = NOW()",
                        "SET `lease_until` = DATE_ADD(NOW(), INTERVAL p_lease_seconds SECOND), `heartbeat_at` = NOW(), `fence` = `fence` + 1"}),
                () -> {
                    // 续租偷涨 fence 时，入参 fence 与库里新值不符，三件套当场不成立，过程直接拒
                    // （比"涨了却仍返回 RENEWED"更严）；fence 确实被涨，「续租不动 fence」那条断言仍能抓到。
                    assertThat(lifecycle(run2, 2, "worker-A", 900, Integer.parseInt(g0), null, null)
                            .get("result_code")).isEqualTo("LEASE_NOT_HELD");
                    assertThat(runCol(run2, "`fence`", "f"))
                            .as("刀四：续租把 fence 涨了 ⇒「fence 不变」这条断言这时必须红")
                            .isEqualTo(String.valueOf(Integer.parseInt(g0) + 1));
                });
        long run3 = newRun();
        assertThat(lifecycle(run3, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        String h0 = runCol(run3, "`fence`", "f");
        assertThat(lifecycle(run3, 2, "worker-A", 900, Integer.parseInt(h0), null, null).get("result_code"))
                .isEqualTo("RENEWED");
        assertThat(runCol(run3, "`fence`", "f")).as("还原后续租又不动 fence 了").isEqualTo(h0);
    }

    /** 摘掉 op=5 的值域门与来源门：请求体自报的限额得以写入，证明 2 元硬闸真的依赖这两道门。 */
    @Test
    void knifeMakingLimitComeFromRequestBodyTakesTeeth() throws Exception {
        long run = newRun();
        assertThat(budget(run, 0, 5, "NULL", "9999.0000", "pt-v1", "fx-v1").get("result_code"))
                .as("起点：值域门拒").isEqualTo("VALUE_GATE_REFUSED");
        long run2 = newRun();
        mutateAndRestore("PROCEDURE", "ops_budget_apply", List.<String[]>of(
                new String[]{"ELSEIF p_amount IS NOT NULL AND p_amount > v_trusted THEN",
                        "ELSEIF FALSE THEN"},
                new String[]{"SET v_derived = IF(p_price_table_version IS NULL OR p_price_table_version = '', NULL, v_trusted);",
                        "SET v_derived = IF(p_price_table_version IS NULL OR p_price_table_version = '', NULL, p_amount);"}),
                () -> {
                    Map<String, String> r = budget(run2, 0, 5, "NULL", "9999.0000", "pt-v1", "fx-v1");
                    assertThat(r.get("result_code"))
                            .as("刀五：限额改成取自请求体 ⇒ 同一发 CALL 会成功（原断言这时必须红）")
                            .isEqualTo("LIMIT_CONFIGURED");
                    assertThat(runCol(run2, "`budget_limit`", "v"))
                            .as("2 元硬闸被合法入口抬到 9999.0000").isEqualTo("9999.0000");
                });
        long run3 = newRun();
        Map<String, String> back = budget(run3, 0, 5, "NULL", "9999.0000", "pt-v1", "fx-v1");
        assertThat(back.get("result_code")).as("还原后值域门又生效").isEqualTo("VALUE_GATE_REFUSED");
        assertThat(runCol(run3, "`budget_limit`", "v")).isEqualTo("2.0000");
    }

    /** 给 op=2 结算也套上限守卫：超额账单被拒而漏记，证明「超额照实入账」是有意设计、断言真的在盯它。 */
    @Test
    void knifeApplyingCeilingToSettlementTakesTeeth() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(budget(run, 1, 1, q("R-" + run + "-1"), "0.3000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RESERVED");
        assertThat(budget(run, 1, 2, q("R-" + run + "-1"), "2.5000", "pt-v1", "fx-v1").get("result_code"))
                .as("起点：超额照实入账").isEqualTo("SETTLED");
        long run2 = newRun();
        assertThat(lifecycle(run2, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(budget(run2, 1, 1, q("R-" + run2 + "-1"), "0.3000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RESERVED");
        mutateAndRestore("PROCEDURE", "ops_budget_apply", List.<String[]>of(
                // 跨行锚点：单行 WHERE 在 op=2 与 op=3 各出现一次，必须带上前一行才只改到结算那一路
                new String[]{"`budget_overrun`  = IF(v_set_ev = 1, 1, `budget_overrun`),\n"
                        + "                   `last_event_seq`  = v_new_seq\n"
                        + "             WHERE id = p_run_id AND `fence` = p_fence AND `budget_reserved` >= v_orig_amt;",
                        "`budget_overrun`  = IF(v_set_ev = 1, 1, `budget_overrun`),\n"
                        + "                   `last_event_seq`  = v_new_seq\n"
                        + "             WHERE id = p_run_id AND `fence` = p_fence AND `budget_reserved` >= v_orig_amt\n"
                        + "               AND `budget_settled` + p_amount <= `budget_limit`;"}),
                () -> {
                    Map<String, String> r = budget(run2, 1, 2, q("R-" + run2 + "-1"), "2.5000", "pt-v1", "fx-v1");
                    assertThat(r.get("result_code"))
                            .as("刀六：给结算加上 settled<=limit 守卫 ⇒ 这笔真实成本被漏记（矩阵行 2 明文禁止）")
                            .isEqualTo("GUARD_REJECTED");
                    assertThat(runCol(run2, "CONCAT_WS('#',`budget_settled`,`budget_overrun`)", "v"))
                            .as("照实入账变成没入账 ⇒ 停止位也置不上").isEqualTo("0.0000#0");
                });
        // 还原 ⇒ 同一发又照实入账
        long run3 = newRun();
        assertThat(lifecycle(run3, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(budget(run3, 1, 1, q("R-" + run3 + "-1"), "0.3000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RESERVED");
        assertThat(budget(run3, 1, 2, q("R-" + run3 + "-1"), "2.5000", "pt-v1", "fx-v1").get("result_code"))
                .as("还原后结算不再受上限守卫挡").isEqualTo("SETTLED");
    }

    /** 摘掉 op=4「必须先有结算事实」的前置校验：待核账可以顶替结算落账，证明该校验真的在挡这条路。 */
    @Test
    void knifeAllowingPendingWithoutSettlementTakesTeeth() throws Exception {
        long run = newRun();
        assertThat(lifecycle(run, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(budget(run, 1, 1, q("R-" + run + "-1"), "0.4000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RESERVED");
        assertThat(budget(run, 1, 4, q("R-" + run + "-1"), "0.4000", "pt-v1", "fx-v1").get("result_code"))
                .as("起点：没有 kind=2 的结算事实 ⇒ 待核账拒（⛔ 用 pending 顶替 settle 落账）")
                .isEqualTo("NO_SETTLEMENT_YET");
        long run2 = newRun();
        assertThat(lifecycle(run2, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(budget(run2, 1, 1, q("R-" + run2 + "-1"), "0.4000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RESERVED");
        mutateAndRestore("PROCEDURE", "ops_budget_apply", List.<String[]>of(
                new String[]{"ELSEIF p_op = 4 AND v_set_here = 0 THEN", "ELSEIF FALSE AND p_op = 4 THEN"}),
                () -> {
                    Map<String, String> r = budget(run2, 1, 4, q("R-" + run2 + "-1"), "0.4000", "pt-v1", "fx-v1");
                    assertThat(r.get("result_code"))
                            .as("刀七：前态断言一摘 ⇒ 未结算的预留被标成待核账（矩阵行 4 的「必须先有结算事实」被破）")
                            .isEqualTo("PENDING");
                    assertThat(eventState(run2)).as("kind=4 的账务事件真落库了").contains(":budget_reconciling:2");
                });
        long run3 = newRun();
        assertThat(lifecycle(run3, 1, "worker-A", 600, 0, null, null).get("result_code")).isEqualTo("CLAIMED");
        assertThat(budget(run3, 1, 1, q("R-" + run3 + "-1"), "0.4000", "pt-v1", "fx-v1").get("result_code"))
                .isEqualTo("RESERVED");
        assertThat(budget(run3, 1, 4, q("R-" + run3 + "-1"), "0.4000", "pt-v1", "fx-v1").get("result_code"))
                .as("还原后前态断言又生效").isEqualTo("NO_SETTLEMENT_YET");
    }
    // __CHUNK_7__
}


