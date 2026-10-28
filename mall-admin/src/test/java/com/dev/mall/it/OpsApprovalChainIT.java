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
import org.springframework.data.redis.core.StringRedisTemplate;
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
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 审批链路的两块关键覆盖：正向全流程（签发挑战 ⇒ 批准成功）与令牌原子消费的并发正确性。
 *
 * <p>为什么需要单独一个类：{@code OpsApprovalChallengeIT} 只覆盖六个负向分支（无令牌/伪造/version 漂移/跨主体/过期/重放），
 * 它跑在 {@code AdminItMiddleware} 的共享夹具库 {@code mall_admin_it} 上，而该库不装 ops 用户脚本，
 * {@code ops_compute_command_digest} 与 {@code ops_approve_plan} 两个例程不存在——挑战签发会停在
 * {@code OPS_DIGEST_UNCOMPUTABLE}，批准永远走不到存储过程调用。因此「签发挑战 ⇒ 批准成功」这条正向链路
 * 与「令牌消费必须原子（Redis GETDEL 或一趟 Lua 完成）」在真实链路下没有覆盖，本类补齐这两块。
 *
 * <p>做法沿用两个既有先例：
 * <ul>
 *   <li>专属 MySQL 容器（{@code withDatabaseName("mall")}，先用 root 灌业务表结构，再经容器内 {@code mysql} CLI 导入
 *       {@code upgrade-ops-user.sql}），照 {@code OpsRepairGatewayIT}——共享夹具库执行不了该脚本；</li>
 *   <li>Spring + MockMvc + 审批权限 seam，照 {@code OpsApprovalChallengeIT}——直接 new 控制器拿不到 Sa-Token 主体。</li>
 * </ul>
 *
 * <p>第 2 组并发用例的断言对实现方式敏感：若把 {@code OpsRepairPlanController.consumeChallenge} 的原子
 * {@code GETDEL}（一趟 Lua）改成先 {@code get} 后 {@code delete} 两步，两个并发请求会在同一把令牌上同时读到值、
 * 都进入 {@code ops_approve_plan}，落败一方的结果码将不再是 {@code OPS_APPROVAL_CHALLENGE_INVALID}，该用例随即失败。
 *
 * <p>用例次序用 {@code @Order} 固定：两组写同一个库，乱序会让计数互相污染。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-m7d2-ops-placeholder-not-a-secret",
        "mall.ops.repair.precheck-secret=it-m7d2-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(OpsApprovalChallengeIT.OpsApprovalAuthSeam.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OpsApprovalChainIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 挑战令牌 Redis 键前缀（与 `OpsRepairPlanController.CHALLENGE_KEY_PREFIX` 逐字一致）。 */
    private static final String CHALLENGE_PREFIX = "mall:ops:approval-challenge:";

    private static final String ACTION = "reconcile_order_payment";
    private static final String PWD_PLACEHOLDER = "'<运行时注入>'";

    /** 与 OpsRepairGatewayIT 逐条同序；尾部多一份 `upgrade-comment-ai-fail.sql`，是 ops 用户脚本声明的前置依赖。 */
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

    /** 与 AdminItMiddleware 同形：admin 上下文里 MinIO bean 要一个真端点（本类不用它，但装配期要有）。 */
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

    @Autowired
    private StringRedisTemplate redis;

    private long planId;
    private long incidentId;

    // ------------------------------------------------------------------
    // 容器准备：专属 mall 库 + 业务表结构 + 容器内 mysql CLI 导入 ops 用户脚本（6 个存储过程 1 个函数）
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
            throw new IllegalStateException("审批链路容器初始化失败（" + e.getClass().getSimpleName() + "）："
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

    /** root 口令按 {@code OpsRepairGatewayIT} / {@code AiQueryGateAuditIT} 的候选依次尝试；两个都不通则直接报错（fail-loud）。 */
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

    /** 把脚本里 4 处 {@code SET @ops_*_pwd} 占位符换成随机口令后，经容器内 mysql CLI 导入。脚本含 {@code DELIMITER $$}，JDBC 整份执行必失败，必须走 CLI。 */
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
        assertThat(out).as("§4/§5 总结闸没过 ⇒ 判「权限迁移未成功」").doesNotContain("FAIL");
        assertThat(scalarLong("SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall'"))
                .as("容器内例程总数（10 过程 + 1 函数；补证据、起草计划、检测归并三过程已登记，原钉值 8）").isEqualTo(11);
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
        if (planId > 0) {
            try (Connection c = root(); Statement s = c.createStatement()) {
                s.execute("DELETE FROM ops_audit_event WHERE detail LIKE '%\"plan_id\": " + planId + "%'");
                s.execute("DELETE FROM ops_repair_plan WHERE id = " + planId);
                s.execute("DELETE FROM ops_incident WHERE id = " + incidentId);
            }
        }
    }

    // ------------------------------------------------------------------
    // 组 1：正向全链路 —— 签发挑战 ⇒ 批准成功（四列同事务写入 + 资格位一次性消费）
    // ------------------------------------------------------------------

    @Test
    @Order(1)
    @DisplayName("组1 阳性全链：GET 挑战 ⇒ POST approve 成功 ⇒ 计划 APPROVED(4)、approved_by/at/digest 三列入库、资格位归 0")
    void issuedChallengeApprovesPlanThroughRealProcedures() throws Exception {
        long plan = seedAwaitingApproval();

        // (a) 签发挑战：真调存储过程 ops_compute_command_digest（若容器缺该例程，这里会返回 OPS_DIGEST_UNCOMPUTABLE）
        MvcResult challenge = mockMvc.perform(get("/ops/repair-plans/" + plan + "/approval-challenge")).andReturn();
        JsonNode cb = json(challenge);
        assertThat(challenge.getResponse().getStatus()).as("HTTP").isEqualTo(200);
        assertThat(cb.path("code").asLong()).as("挑战签发信封 code（data=%s）", cb.path("data").toString())
                .isEqualTo(200L);
        String token = cb.path("data").path("confirmation_token").asText();
        assertThat(token).as("一次性令牌").startsWith("AC-").hasSize(35);
        assertThat(cb.path("data").path("expires_in").asInt()).as("TTL").isEqualTo(300);
        assertThat(cb.path("data").path("command_digest").asText()).as("回显摘要前 8 位").hasSize(8);

        // 前置确认：令牌确实写进了 Redis（否则「消费成功」的读数与「压根没存」无法区分）
        String key = CHALLENGE_PREFIX + token;
        assertThat(redis.hasKey(key)).as("签发后令牌在 Redis 里").isTrue();

        // (b) 批准：真调存储过程 ops_approve_plan
        MvcResult approve = mockMvc.perform(post("/ops/repair-plans/" + plan + "/approve")
                        .header("If-Match", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmation_token\":\"" + token + "\"}"))
                .andReturn();
        JsonNode ab = json(approve);
        assertThat(approve.getResponse().getStatus()).as("HTTP（body=%s）", ab.toString()).isEqualTo(200);
        assertThat(ab.path("data").path("result_code").asText()).as("批准过程结果码").isEqualTo("APPROVED");
        assertThat(ab.path("data").path("status_name").asText()).as("回读实际态").isEqualTo("APPROVED");

        // (c) 令牌一次性：消费后 Redis 键消失
        assertThat(redis.hasKey(key)).as("GETDEL 消费后令牌即删").isFalse();

        // (d) 库侧验证：四列同事务写入 + 资格位消费（直接读库断言，不依赖 HTTP 回包）
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + plan)).as("计划 APPROVED(4)").isEqualTo(4);
        assertThat(scalar("SELECT approved_by FROM ops_repair_plan WHERE id=" + plan))
                .as("审批人 = Sa-Token 主体（⛔ 非请求体自报）").isEqualTo(OpsApprovalChallengeIT.IT_OPS_ADMIN_NAME);
        assertThat(scalar("SELECT approved_at FROM ops_repair_plan WHERE id=" + plan)).as("批准时间已落").isNotNull();
        assertThat(scalar("SELECT approved_command_digest FROM ops_repair_plan WHERE id=" + plan))
                .as("摘要已固化 64 位").hasSize(64);
        assertThat(scalarLong("SELECT approval_eligible FROM ops_repair_plan WHERE id=" + plan))
                .as("资格位一次性消费 ⇒ 0").isEqualTo(0);
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_audit_event WHERE event_key="
                + q("plan:" + plan + ":APPROVE:" + OpsApprovalChallengeIT.IT_OPS_ADMIN_NAME + ":v1")))
                .as("同事务审计入账").isEqualTo(1);
        planId = plan;
    }

    // ------------------------------------------------------------------
    // 组 2：原子消费 —— 并发双请求同一令牌，恰一个批准
    // ------------------------------------------------------------------

    /**
     * 验证「令牌消费必须原子（Redis GETDEL 或一趟 Lua 完成）」：把同一枚令牌同时投给两个并发 approve 请求。
     * 原子 GETDEL 下恰有一个请求拿到令牌，另一个取不到、失败关闭并返回 {@code OPS_APPROVAL_CHALLENGE_INVALID}；
     * 若实现退化成「先 get 后 delete」两步，两个请求都会读到值并进入存储过程，落败一方的结果码将不再是
     * INVALID，本用例随即失败。
     */
    @Test
    @Order(2)
    @DisplayName("组2 原子消费并发：同令牌双请求 ⇒ 恰一个 APPROVED、落败者 409 OPS_APPROVAL_CHALLENGE_INVALID")
    void concurrentApprovalsWithSameTokenYieldExactlyOneApproval() throws Exception {
        String lastPot = null;
        for (int round = 0; round < 3; round++) {
            long plan = seedAwaitingApproval();
            MvcResult challenge = mockMvc.perform(get("/ops/repair-plans/" + plan + "/approval-challenge")).andReturn();
            JsonNode cb = json(challenge);
            assertThat(cb.path("code").asLong()).as("第 %s 轮挑战签发成功", round + 1).isEqualTo(200L);
            String token = cb.path("data").path("confirmation_token").asText();

            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);
            MvcResult[] results = new MvcResult[2];
            for (int i = 0; i < 2; i++) {
                final int idx = i;
                new Thread(() -> {
                    try {
                        start.await();
                        results[idx] = mockMvc.perform(post("/ops/repair-plans/" + plan + "/approve")
                                        .header("If-Match", "1")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"confirmation_token\":\"" + token + "\"}"))
                                .andReturn();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    } finally {
                        done.countDown();
                    }
                }).start();
            }
            start.countDown();
            assertThat(done.await(30, TimeUnit.SECONDS)).as("第 %s 轮双请求都在时限内返回", round + 1).isTrue();

            int approved = 0;
            for (MvcResult r : results) {
                assertThat(r).as("第 %s 轮两枚请求都必须有回包", round + 1).isNotNull();
                JsonNode b = json(r);
                if ("APPROVED".equals(b.path("data").path("result_code").asText())) {
                    approved++;
                } else {
                    assertThat(b.path("code").asLong()).as("第 %s 轮落败者信封 code（body=%s）", round + 1, b.toString())
                            .isEqualTo(409L);
                    lastPot = b.path("message").asText();
                    assertThat(lastPot).as("第 %s 轮落败者必须停在「令牌取不到」（原子消费的证据；变异靶下会变成过程侧结果码）",
                            round + 1).isEqualTo("OPS_APPROVAL_CHALLENGE_INVALID");
                }
            }
            assertThat(approved).as("第 %s 轮恰一个批准（原子消费 ⇒ 另枚取不到令牌）", round + 1).isEqualTo(1);
            assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + plan))
                    .as("第 %s 轮计划落到 APPROVED(4)", round + 1).isEqualTo(4);
            assertThat(scalarLong("SELECT COUNT(*) FROM ops_audit_event WHERE event_key="
                    + q("plan:" + plan + ":APPROVE:" + OpsApprovalChallengeIT.IT_OPS_ADMIN_NAME + ":v1")))
                    .as("第 %s 轮恰一条批准审计（⛔ 无第二次批准）", round + 1).isEqualTo(1);
            planId = plan;
        }
        assertThat(lastPot).isNotNull();
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    /** 造「事件 + 修复计划(状态 1)」，经两次合法状态推进到 AWAITING_APPROVAL(3) 且资格位=1；返回 planId。 */
    private long seedAwaitingApproval() throws Exception {
        long incident;
        long plan;
        try (Connection c = root()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO ops_incident (incident_no, fingerprint, type, title, detected_at, status)"
                            + " VALUES (?, ?, 'PAY_ORDER_MISMATCH', 'IT-M7d2', NOW(), 2)",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, "INC-ITM7D2-" + UUID.randomUUID().toString().substring(0, 12));
                ps.setString(2, "fp-itm7d2:" + UUID.randomUUID());
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    rs.next();
                    incident = rs.getLong(1);
                }
            }
            String params = "JSON_OBJECT('order_id', " + incident + ", 'amount', '10.00', 'currency', 'CNY')";
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO ops_repair_plan (incident_id, version, action, preconditions, params,"
                            + " risk_level, created_by) VALUES (?, 1, '" + ACTION + "',"
                            + " JSON_OBJECT('paid', false), " + params + ", 2, 'agent')",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, incident);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    rs.next();
                    plan = rs.getLong(1);
                }
            }
        }
        Map<String, String> a = callProc("ops_plan_transition", String.valueOf(plan), "1", "2",
                q("human:ops"), q("precheck"));
        assertThat(a.get("result_code")).as("1→2 合法边").isEqualTo("TRANSITIONED");
        Map<String, String> b = callProc("ops_plan_transition", String.valueOf(plan), "2", "3",
                q("human:ops"), q("submit"));
        assertThat(b.get("result_code")).as("2→3 合法边（发资格位）").isEqualTo("TRANSITIONED");
        assertThat(b.get("approval_eligible")).as("2→3 之后资格位=1").isEqualTo("1");
        incidentId = incident;
        planId = plan;
        return plan;
    }

    // ------------------------------------------------------------------
    // 测试工具方法
    // ------------------------------------------------------------------

    /** 调用一个存储过程（入参一律拼成 SQL 字面量，避免 JDBC 驱动猜参数类型）；断言其只返回一个结果集且恰一行。 */
    private static Map<String, String> callProc(String routine, String... literalArgs) {
        String sql = "CALL mall." + routine + "(" + String.join(",", literalArgs) + ")";
        try (Connection c = root(); Statement s = c.createStatement()) {
            boolean hasRs = s.execute(sql);
            assertThat(hasRs).as("%s 必须返回结果集", routine).isTrue();
            Map<String, String> out = new LinkedHashMap<>();
            try (ResultSet rs = s.getResultSet()) {
                ResultSetMetaData md = rs.getMetaData();
                assertThat(rs.next()).as("%s 结果集恰好一行", routine).isTrue();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    out.put(md.getColumnLabel(i), rs.getString(i));
                }
                assertThat(rs.next()).as("%s 结果集只有一行", routine).isFalse();
            }
            while (s.getMoreResults() || s.getUpdateCount() != -1) {
                // CALL 之后不该有第二个结果集
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("CALL " + routine + " 失败：" + e.getMessage(), e);
        }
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

    private static String q(String raw) {
        return "'" + raw.replace("'", "''") + "'";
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
