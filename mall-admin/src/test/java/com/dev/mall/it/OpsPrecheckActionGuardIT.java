package com.dev.mall.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 保护的行为：运维修复计划的 precheck 预检必须核验「计划动作已在注册表中且 enabled=true」，
 * 禁用档与未注册的动作都不能通过预检、拿不到预检令牌。
 *
 * <p>precheck 返回的 checks[] 原本只有四类（plan_status_precheckable / incident_active /
 * command_digest_computable / precondition_snapshot:*），没有一条核验动作的注册与启用状态；
 * Java 侧对动作注册表只有 actionRegistry.list()/schema() 两个只读入口，也没有任何执行前的
 * enabled 判定。于是指向 enabled=false 动作（本测试用 close_refund_request，状态 l3_forbidden；
 * 沿革：原锚点 reconcile_refund_status 于 2026-10-28 MO-R9 翻 enabled 后换锚）
 * 的计划照样能通过 precheck 拿到令牌，只能靠 execute 阶段失败兜底。本测试把这条守卫固定为
 * checks[] 中的 action_registered_and_enabled 检查项。
 *
 * <p>夹具约束：precheck 会真实调用存储例程 ops_compute_command_digest，共享夹具库
 * mall_admin_it 未安装该例程，因此本类自建专属 MySQL 容器（库名 mall，root 灌业务表，
 * 再经容器内 mysql CLI 灌 upgrade-ops-user.sql 建 ops 账号与例程）；登录守卫与 Sa-Token
 * 主体复用 OpsApprovalChallengeIT.OpsApprovalAuthSeam。
 *
 * <p>断言有效性：若把 precheck 中的 action_registered_and_enabled 守卫摘掉，
 * 第 2、3 组用例必须恰好失败（passed 变 true、blocking_reasons 变空），第 1 组仍通过。
 *
 * <p>第 4~7 组覆盖命令摘要的输入形状：规划器形状（params/preconditions 都是 JSON 对象）与
 * 前端试过的四种 params 形状都应能算出摘要；数组前置、嵌套参数、非零金额折叠到 0 是
 * ops_compute_command_digest 用 SIGNAL 抛出的三条真实拒因。用例先直接调
 * ops_compute_command_digest(?, ?) 取错误原文，再走 precheck 端点验证其翻成 passed=false。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-m10b-ops-placeholder-not-a-secret",
        "mall.ops.repair.precheck-secret=it-m10b-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(OpsApprovalChallengeIT.OpsApprovalAuthSeam.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OpsPrecheckActionGuardIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 注册表里 enabled=true 的动作，用作守卫应放行的正向样例。 */
    private static final String ACTION_ENABLED = "reconcile_order_payment";
    /** 注册表里 enabled=false、status=l3_forbidden 的动作，用作守卫应拦截的反例
     *  （沿革：原锚点 reconcile_refund_status 于 2026-10-28 MO-R9 翻 enabled 后换锚）。 */
    private static final String ACTION_DISABLED = "close_refund_request";
    /** 未登记进 document/ops/actions.yaml 的动作名，用作未注册动作的反例（注册不等于允许执行）。 */
    private static final String ACTION_UNKNOWN = "not_a_registered_action";

    private static final String PWD_PLACEHOLDER = "'<运行时注入>'";
    private static final String GUARD_CHECK = "action_registered_and_enabled";

    /** 业务表脚本清单，逐条顺序与 OpsApprovalChainIT 一致（upgrade-ops-user.sql 对这些前置脚本有点名要求）。 */
    private static final List<String> SCHEMA_SCRIPTS = List.of(
            "mall.sql", "upgrade-seckill.sql", "upgrade-comment.sql", "upgrade-payment.sql",
            "upgrade-return-tracking.sql", "upgrade-es-sync-fail.sql", "upgrade-cms-help.sql",
            "upgrade-t54.sql", "upgrade-comment-suspicion.sql",
            "upgrade-t55.sql", "upgrade-t56.sql", "upgrade-t57.sql",
            "upgrade-comment-ai-fail.sql",
            "upgrade-ops-tables.sql");

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mall")
            .withUsername("mall_it")
            .withPassword("mall_it")
            .withUrlParam("allowMultiQueries", "true");

    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);

    private static final GenericContainer<?> MINIO = new GenericContainer<>("minio/minio:RELEASE.2025-03-12T18-04-18Z")
            .withExposedPorts(9000)
            .withEnv("MINIO_ROOT_USER", "minioadmin")
            .withEnv("MINIO_ROOT_PASSWORD", "minioadmin")
            .withCommand("server /data")
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).forStatusCode(200));

    private static volatile boolean provisioned;
    private static String rootPw;
    private static String readerPwd;
    private static String writerPwd;
    private static String writerAdminPwd;
    private static String definerPwd;

    @Autowired
    private MockMvc mockMvc;

    private long planId;
    private long incidentId;
    /** 摘要形状矩阵用例会一次造多行计划，清理时按列表逐行删；单值字段保留给只造一行的用例。 */
    private final List<Long> planIds = new ArrayList<>();
    private final List<Long> incidentIds = new ArrayList<>();

    // ------------------------------------------------------------------
    // 容器准备：专属 mall 库 + 业务表 + 经容器内 mysql CLI 灌 ops 用户脚本（6 个存储过程 + 1 个函数）
    // ------------------------------------------------------------------

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        provision();
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(REDIS.getMappedPort(6379)));
    }

    private static synchronized void provision() {
        if (provisioned) {
            return;
        }
        MYSQL.start();
        try {
            applyBusinessSchema();
            applyUserScriptWithFreshPasswords();
        } catch (SQLException | java.io.IOException e) {
            throw new IllegalStateException("precheck 守卫容器初始化失败（" + e.getClass().getSimpleName() + "）："
                    + e.getMessage(), e);
        }
        REDIS.start();
        MINIO.start();
        provisioned = true;
    }

    private static void applyBusinessSchema() throws SQLException, java.io.IOException {
        try (Connection c = root(); Statement s = c.createStatement()) {
            for (String script : SCHEMA_SCRIPTS) {
                s.execute(readSql(script));
                while (s.getMoreResults() || s.getUpdateCount() != -1) {
                    // 排空多结果集
                }
            }
        }
    }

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
        throw new IllegalStateException("专属容器拿不到 root 连接（两个候选口令都不通）："
                + (last == null ? "?" : last.getMessage()), last);
    }

    private static void applyUserScriptWithFreshPasswords() throws SQLException, java.io.IOException {
        readerPwd = randomSecret();
        writerPwd = randomSecret();
        writerAdminPwd = randomSecret();
        definerPwd = randomSecret();
        String injected = readSql("upgrade-ops-user.sql");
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
        assertThat(rootPw).as("前置：建库步骤已用 root 连上（CLI 投递复用同一条口令）").isNotNull();
        ProcessBuilder pb = new ProcessBuilder("docker", "exec", "-i", "-e", "MYSQL_PWD=" + rootPw,
                MYSQL.getContainerId(), "mysql", "-uroot", "--default-character-set=utf8mb4", "--database=mall");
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
        assertThat(scalarLong("SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall'"))
                .as("容器内例程总数（10 过程 + 1 函数 = 11；三枚补登记例程 ops_run_append_evidence /"
                    + " ops_run_draft_plan / ops_detect_upsert_incident 由 R6 §三bis 登记，2026-10-28 本类同口径跟进 ——"
                    + " 同族钉值 OpsRepairGatewayIT:395 已在 R6 修过）").isEqualTo(11);
    }

    @AfterAll
    static void teardown() {
        readerPwd = null;
        writerPwd = null;
        writerAdminPwd = null;
        definerPwd = null;
        rootPw = null;
    }

    @AfterEach
    void cleanUp() throws Exception {
        try (Connection c = root(); Statement s = c.createStatement()) {
            for (long p : planIds) {
                s.execute("DELETE FROM ops_audit_event WHERE detail LIKE '%\"plan_id\": " + p + "%'");
                s.execute("DELETE FROM ops_repair_plan WHERE id = " + p);
            }
            for (long i : incidentIds) {
                s.execute("DELETE FROM ops_incident WHERE id = " + i);
            }
        } finally {
            planIds.clear();
            incidentIds.clear();
            planId = 0;
            incidentId = 0;
        }
    }

    // ------------------------------------------------------------------
    // 组 1：正向对照 —— enabled=true 的动作应通过守卫（防止守卫恒为 false 时测试仍全部通过）
    // ------------------------------------------------------------------

    @Test
    @Order(1)
    @DisplayName("组1 阳性对照：action=reconcile_order_payment(enabled=true) ⇒ 守卫条 passed=true 且不阻断预检")
    void enabledActionPassesTheGuard() throws Exception {
        long plan = seedPlan(ACTION_ENABLED);

        JsonNode body = precheck(plan);
        assertThat(body.path("code").asLong()).as("信封 code（body=%s）", body.toString()).isEqualTo(200L);

        JsonNode guard = findCheck(body.path("data").path("checks"), GUARD_CHECK);
        assertThat(guard).as("checks[] 里必须有 %s 这一条（body=%s）", GUARD_CHECK, body.toString()).isNotNull();
        assertThat(guard.path("passed").asBoolean()).as("enabled=true 的动作该条为绿").isTrue();
        assertThat(guard.path("detail").asText()).as("detail 回显动作名与启用态").contains(ACTION_ENABLED);
        assertThat(body.path("data").path("passed").asBoolean()).as("该动作不被守卫阻断").isTrue();
        assertThat(body.path("data").path("blocking_reasons").size()).as("blocking 为空").isZero();
        assertThat(body.path("data").path("precheck_id").asText()).as("阳性对照须真签到预检令牌").isNotBlank();
    }

    // ------------------------------------------------------------------
    // 组 2：反例 —— enabled=false 的动作被拒（禁用档不可执行）
    // ------------------------------------------------------------------

    @Test
    @Order(2)
    @DisplayName("组2 反证：action=close_refund_request(enabled=false/l3_forbidden) ⇒ passed=false + blocking 点名该动作")
    void disabledActionIsBlockedWithNamedReason() throws Exception {
        long plan = seedPlan(ACTION_DISABLED);

        JsonNode body = precheck(plan);
        JsonNode data = body.path("data");
        JsonNode guard = findCheck(data.path("checks"), GUARD_CHECK);
        assertThat(guard).as("checks[] 里必须有 %s 这一条（body=%s）", GUARD_CHECK, body.toString()).isNotNull();
        assertThat(guard.path("passed").asBoolean()).as("enabled=false 的动作该条为红").isFalse();
        assertThat(data.path("passed").asBoolean()).as("整体 passed=false").isFalse();
        assertThat(data.path("precheck_id").isNull() || data.path("precheck_id").asText().isEmpty())
                .as("被拒时 ⛔ 不签发预检令牌（body=%s）", body.toString()).isTrue();

        String reasons = data.path("blocking_reasons").toString();
        assertThat(reasons).as("blocking_reasons 点名该动作").contains(ACTION_DISABLED);
        assertThat(reasons).as("并回显它为什么不能执行（未启用）").contains("未启用");
    }

    // ------------------------------------------------------------------
    // 组 3：反例 —— 未注册动作同样被拒（注册不等于允许执行）
    // ------------------------------------------------------------------

    @Test
    @Order(3)
    @DisplayName("组3 反证：action=not_a_registered_action（未注册）⇒ passed=false + blocking 点名未注册")
    void unregisteredActionIsBlocked() throws Exception {
        long plan = seedPlan(ACTION_UNKNOWN);

        JsonNode body = precheck(plan);
        JsonNode data = body.path("data");
        JsonNode guard = findCheck(data.path("checks"), GUARD_CHECK);
        assertThat(guard).as("checks[] 里必须有 %s 这一条（body=%s）", GUARD_CHECK, body.toString()).isNotNull();
        assertThat(guard.path("passed").asBoolean()).as("未注册动作该条为红").isFalse();
        assertThat(data.path("passed").asBoolean()).as("整体 passed=false").isFalse();

        String reasons = data.path("blocking_reasons").toString();
        assertThat(reasons).as("blocking_reasons 点名该动作").contains(ACTION_UNKNOWN);
        assertThat(reasons).as("并回显它为什么不能执行（未注册）").contains("未注册");
    }

    // ------------------------------------------------------------------
    // 组 4~7：命令摘要的输入形状矩阵
    // ------------------------------------------------------------------

    @Test
    @Order(4)
    @DisplayName("组4 WO-3：前端四种 params 形状都能算出摘要（command_digest_computable=true）——params 形状不是卡点")
    void digestComputesForAllFourFrontendParamsShapes() throws Exception {
        String[] shapes = {
                "JSON_OBJECT('order_id', 1, 'amount', 198.00)",
                "JSON_OBJECT('order_id', 1, 'amount', CAST('198.00' AS DECIMAL(10,2)))",
                "JSON_OBJECT('order_id', 1, 'amount', '198.00')",
                "JSON_OBJECT('order_id', 1)",
        };
        for (String shape : shapes) {
            long plan = seedPlanRaw(ACTION_ENABLED, "JSON_OBJECT('paid', false)", shape);
            JsonNode body = precheck(plan);
            JsonNode data = body.path("data");
            JsonNode digestCheck = findCheck(data.path("checks"), "command_digest_computable");
            assertThat(digestCheck).as("必须有摘要 check（shape=%s）", shape).isNotNull();
            assertThat(digestCheck.path("passed").asBoolean())
                    .as("四种 params 形状都应可算（shape=%s，body=%s）", shape, body).isTrue();
            assertThat(data.path("passed").asBoolean()).as("整体预检应通过（shape=%s）", shape).isTrue();
            assertThat(data.path("precheck_id").asText()).as("必须真签到令牌（shape=%s）", shape).isNotBlank();
            assertThat(digestOrError(plan, 1)).as("直接调函数也必须回 64 位摘要（shape=%s）", shape)
                    .matches("[0-9a-f]{64}");
        }
        // 回读三种 amount 的 JSON 类型：不同 MySQL 8.0 实例上字面量可能落 DECIMAL 或 DOUBLE，
        // 函数对两种类型走同一分支、都能算摘要，因此断言接受二者之一；字符串 amount 固定为 STRING
        assertThat(scalar("SELECT JSON_TYPE(JSON_EXTRACT(params, '$.amount')) FROM ops_repair_plan"
                + " WHERE id = " + planIds.get(planIds.size() - 4))).as("字面量 198.00").isIn("DECIMAL", "DOUBLE");
        assertThat(scalar("SELECT JSON_TYPE(JSON_EXTRACT(params, '$.amount')) FROM ops_repair_plan"
                + " WHERE id = " + planIds.get(planIds.size() - 3))).as("CAST DECIMAL").isIn("DECIMAL", "DOUBLE");
        assertThat(scalar("SELECT JSON_TYPE(JSON_EXTRACT(params, '$.amount')) FROM ops_repair_plan"
                + " WHERE id = " + planIds.get(planIds.size() - 2))).as("字符串").isEqualTo("STRING");
    }

    @Test
    @Order(5)
    @DisplayName("组5 WO-3：preconditions 是数组（手工造计划的自然形状）⇒ 函数 SIGNAL「顶层必须是 JSON 对象」⇒ precheck passed=false 且无令牌")
    void arrayPreconditionsMakeDigestUncomputable() throws Exception {
        long plan = seedPlanRaw(ACTION_ENABLED,
                "JSON_ARRAY('订单存在且 delete_status=0', 'status=0（待付款）')",
                "JSON_OBJECT('order_id', 1, 'amount', 198.00)");

        String direct = digestOrError(plan, 1);
        assertThat(direct).as("数组前置必须被函数拒绝").startsWith("ERROR:");
        assertThat(direct).as("拒因原文（这是「不可重算」的真因）").contains("顶层必须是 JSON 对象");

        JsonNode data = precheck(plan).path("data");
        assertThat(findCheck(data.path("checks"), "command_digest_computable").path("passed").asBoolean())
                .as("precheck 的摘要 check 必须为红").isFalse();
        assertThat(data.path("passed").asBoolean()).as("整体预检不通过").isFalse();
        assertThat(data.path("precheck_id").isNull() || data.path("precheck_id").asText().isEmpty())
                .as("⛔ 不许签发预检令牌").isTrue();
        assertThat(data.path("blocking_reasons").toString()).as("blocking 点名摘要重算失败")
                .contains("命令摘要重算失败");
    }

    @Test
    @Order(6)
    @DisplayName("组6 WO-3：params 含嵌套对象 ⇒ 函数 SIGNAL「参数形状超出 v1 编码规则」")
    void nestedParamsMakeDigestUncomputable() throws Exception {
        long plan = seedPlanRaw(ACTION_ENABLED, "JSON_OBJECT('paid', false)",
                "JSON_OBJECT('order_id', 1, 'meta', JSON_OBJECT('x', 1))");

        String direct = digestOrError(plan, 1);
        assertThat(direct).startsWith("ERROR:");
        assertThat(direct).as("嵌套深度 ≥2 必须被拒（⛔ 静默压平）").contains("参数形状超出 v1 编码规则");

        JsonNode data = precheck(plan).path("data");
        assertThat(findCheck(data.path("checks"), "command_digest_computable").path("passed").asBoolean()).isFalse();
        assertThat(data.path("passed").asBoolean()).isFalse();
    }

    @Test
    @Order(7)
    @DisplayName("组7 WO-3：非零金额折叠到 0（0.00001）⇒ 函数 SIGNAL；且「数字/字符串/缺失」三种 amount 摘要各不相同")
    void amountScaleAndTypeTagRules() throws Exception {
        long collapsed = seedPlanRaw(ACTION_ENABLED, "JSON_OBJECT('paid', false)",
                "JSON_OBJECT('order_id', 1, 'amount', 0.00001)");
        String direct = digestOrError(collapsed, 1);
        assertThat(direct).startsWith("ERROR:");
        assertThat(direct).contains("金额非零却归一到 0.0000");

        long number = seedPlanRaw(ACTION_ENABLED, "JSON_OBJECT('paid', false)",
                "JSON_OBJECT('order_id', 1, 'amount', 198.00)");
        long string = seedPlanRaw(ACTION_ENABLED, "JSON_OBJECT('paid', false)",
                "JSON_OBJECT('order_id', 1, 'amount', '198.00')");
        long absent = seedPlanRaw(ACTION_ENABLED, "JSON_OBJECT('paid', false)",
                "JSON_OBJECT('order_id', 1)");
        String dNumber = digestOrError(number, 1);
        String dString = digestOrError(string, 1);
        String dAbsent = digestOrError(absent, 1);
        assertThat(dNumber).matches("[0-9a-f]{64}");
        assertThat(dString).matches("[0-9a-f]{64}");
        assertThat(dAbsent).matches("[0-9a-f]{64}");
        assertThat(dNumber).as("数字 198.00 编 DEC；字符串 \"198.00\" 编 STR ⇒ 摘要必须不同（类型标签固定）")
                .isNotEqualTo(dString);
        assertThat(dNumber).as("缺 amount 编 ABSENT ⇒ 与有值不同").isNotEqualTo(dAbsent);
    }

    /** 造 incident(status=2) + plan(status=3)；preconditions/params 以 SQL 表达式直接写入库，便于构造任意 JSON 形状（不经被测接口造数）。 */
    private long seedPlanRaw(String action, String preconditionsSql, String paramsSql) throws Exception {
        long incident;
        long plan;
        try (Connection c = root()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO ops_incident (incident_no, fingerprint, type, title, detected_at, status)"
                            + " VALUES (?, ?, 'PAY_ORDER_MISMATCH', 'IT-WO3', NOW(), 2)",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, "INC-ITWO3-" + UUID.randomUUID().toString().substring(0, 12));
                ps.setString(2, "fp-itwo3:" + UUID.randomUUID());
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    rs.next();
                    incident = rs.getLong(1);
                }
            }
            try (Statement s = c.createStatement()) {
                s.executeUpdate("INSERT INTO ops_repair_plan (incident_id, version, action, preconditions, params,"
                                + " risk_level, created_by, status) VALUES (" + incident + ", 1, '" + action + "', "
                                + preconditionsSql + ", " + paramsSql + ", 2, 'it-wo3', 3)",
                        Statement.RETURN_GENERATED_KEYS);
                try (ResultSet rs = s.getGeneratedKeys()) {
                    rs.next();
                    plan = rs.getLong(1);
                }
            }
        }
        incidentId = incident;
        planId = plan;
        incidentIds.add(incident);
        planIds.add(plan);
        return plan;
    }

    /** 直接调用存储例程 ops_compute_command_digest：成功返回 64 位摘要，函数 SIGNAL 时返回 "ERROR: <拒因原文>"；保留拒因原文供断言比对，而不是只看结果是否为 null。 */
    private static String digestOrError(long planId, int schemaVersion) {
        try (Connection c = root();
             PreparedStatement ps = c.prepareStatement("SELECT ops_compute_command_digest(?, ?)")) {
            ps.setLong(1, planId);
            ps.setInt(2, schemaVersion);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : "ERROR: 空结果";
            }
        } catch (SQLException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    // ------------------------------------------------------------------
    // 夹具 / 工装
    // ------------------------------------------------------------------

    /** 造 incident(status=2) + 计划（status=3，AWAITING_APPROVAL）；状态直接写 3 跳过状态机推进，因为本测试只针对 precheck 的动作守卫。 */
    private long seedPlan(String action) throws Exception {
        long incident;
        long plan;
        try (Connection c = root()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO ops_incident (incident_no, fingerprint, type, title, detected_at, status)"
                            + " VALUES (?, ?, 'PAY_ORDER_MISMATCH', 'IT-M10b', NOW(), 2)",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, "INC-ITM10B-" + UUID.randomUUID().toString().substring(0, 12));
                ps.setString(2, "fp-itm10b:" + UUID.randomUUID());
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    rs.next();
                    incident = rs.getLong(1);
                }
            }
            String params = "JSON_OBJECT('order_id', " + incident + ", 'amount', '10.00', 'currency', 'CNY')";
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO ops_repair_plan (incident_id, version, action, preconditions, params,"
                            + " risk_level, created_by, status) VALUES (?, 1, '" + action + "',"
                            + " JSON_OBJECT('paid', false), " + params + ", 2, 'agent', 3)",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, incident);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    rs.next();
                    plan = rs.getLong(1);
                }
            }
        }
        incidentId = incident;
        planId = plan;
        incidentIds.add(incident);
        planIds.add(plan);
        return plan;
    }

    private JsonNode precheck(long plan) throws Exception {
        MvcResult r = mockMvc.perform(post("/ops/repair-plans/" + plan + "/precheck")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andReturn();
        return json(r);
    }

    private static JsonNode findCheck(JsonNode checks, String name) {
        for (JsonNode c : checks) {
            if (name.equals(c.path("name").asText())) {
                return c;
            }
        }
        return null;
    }

    private static String scalar(String sql) {
        try (Connection c = root(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) {
            throw new IllegalStateException("回读失败：" + e.getMessage() + " / " + trim(sql, 160), e);
        }
    }

    private static long scalarLong(String sql) {
        String v = scalar(sql);
        assertThat(v).as("回读必须有行：%s", trim(sql, 120)).isNotNull();
        return Long.parseLong(v);
    }

    private static JsonNode json(MvcResult r) throws Exception {
        return MAPPER.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static int countMatches(Pattern p, String text) {
        int n = 0;
        java.util.regex.Matcher m = p.matcher(text);
        while (m.find()) {
            n++;
        }
        return n;
    }

    private static String trim(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String randomSecret() {
        return "it-" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String readSql(String name) throws java.io.IOException {
        Path dir = null;
        for (Path candidate : List.of(Paths.get("..", "document", "sql"), Paths.get("document", "sql"))) {
            if (Files.isDirectory(candidate)) {
                dir = candidate;
                break;
            }
        }
        if (dir == null) {
            throw new java.io.IOException("找不到 document/sql 目录（surefire 的工作目录是模块目录还是仓库根？）");
        }
        return Files.readString(dir.resolve(name), StandardCharsets.UTF_8);
    }
}
