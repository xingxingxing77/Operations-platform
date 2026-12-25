package com.dev.mall.it;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.constant.SeckillKeyUtil;
import com.dev.mall.admin.ops.repair.OpsRepairGateway;
import com.dev.mall.admin.ops.repair.OpsRepairVerifier;
import com.dev.mall.admin.marketing.dao.SeckillStockAdminDao;
import com.dev.mall.admin.product.dto.EsSyncFailRow;
import com.dev.mall.admin.product.dto.EsSyncReplayResult;
import com.dev.mall.admin.marketing.dto.SeckillStockView;
import com.dev.mall.admin.shared.client.PortalOpsClient;
import com.dev.mall.admin.shared.client.SearchIndexClient;
import com.dev.mall.admin.ops.repair.ActionRegistry;
import com.dev.mall.admin.aftersale.service.OmsOrderReturnApplyService;
import com.dev.mall.admin.order.service.OmsOrderService;
import com.dev.mall.admin.product.service.ProductIndexSyncService;
import com.dev.mall.admin.marketing.service.SeckillStockAdminService;
import com.dev.mall.admin.marketing.service.impl.SeckillStockAdminServiceImpl;

import feign.Response;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;

import javax.sql.DataSource;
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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code OpsRepairGateway}（运营修复动作执行网关）的行为测试集，覆盖：
 * 批准后执行、独立验证器按库读数判 VERIFIED 并回写计划/事件终态（组 1）；
 * 同键幂等与异键冲突（组 2）；incident 离场后计划转 STALE（组 3）；
 * portal 回 200 但未写库时验证器判 FAILED（组 4）；风险等级 L3 拒执（组 5）；
 * 执行人不得等于审批人（组 6）；响应丢失转 RECOVERING 后按库读数恢复且无第二次副作用（组 7）；
 * 恢复扫描领取、双 worker 竞争与迟到请求（组 8）；
 * portal 4xx 契约信封按明确失败处理而不误判为「响应丢失」（组 9/组 10）；
 * 禁用/未注册动作即使拿到有效 precheck 令牌也被网关自身拒绝（组 11/组 12）；
 * 注册表 schema_version 变更使命令摘要失效（组 13）；动作必须有网关执行器（组 14）；
 * L1 免审批档从 PRECHECKED 直进执行（组 15）；秒杀余量重推（组 16）；
 * 异步 ES 失败账重放（组 17）；超时关单扫描（组 18）；库存锁定账修复（组 19）；
 * 模型建议计划进真实执行链（组 19 实验）；已支付订单关闭（组 20）；
 * 以及终态回写被恢复方夺权后原线程不得覆写结果（Order 99）。
 *
 * <p>形制同 {@code OpsRoutineBehaviorIT}（专属容器 + 用 mysql CLI 灌 {@code upgrade-ops-user.sql}）：
 * 不走 Spring 上下文——本测试只关心网关层编排（守卫顺序 / 幂等 / 审计 / fencing），
 * 直构 {@code OpsRepairGateway}+{@code OpsRepairVerifier}+桩 {@code PortalOpsClient}，
 * 既最精确也最快，且避开 nacos / sa-token / Feign HTTP 抖动。
 *
 * <p>专属容器必须叫 {@code mall}（见 {@link MySQLContainer#withDatabaseName}）：{@code upgrade-ops-user.sql}
 * 是 {@code mall.} 限定的表级授权 + {@code SQL SECURITY DEFINER}，在名为 {@code mall_admin_it} 的共享夹具库里
 * 无法执行（MySQL 报 1227/1146），只能在自带 {@code mall} 库的容器里灌入。
 * 同样做法的先例：portal 的 {@code OpsRoutineBehaviorIT} / {@code UnmigratedSchemaGuardIT}。
 *
 * <p>夹具脚本比 {@code AdminItMiddleware} 多一份 {@code upgrade-comment-ai-fail.sql}：
 * ops 用户脚本的前置断言要求 {@code pms_comment_ai_fail_log} 在位，而中间件那份清单没有它
 * （不改既有中间件，本测试自带清单）。
 *
 * <p>守卫失效自检：把 {@code OpsRepairGateway.execute()} 的职责分离守卫（源码约第 290~294 行
 * {@code if (actor.equals(approvedBy))} 那段）摘掉重跑，第 6 组 {@code executorMustDifferFromApprover}
 * 必须失败；对源码做的每次临时改动都要按字节还原，并用 sha256 回读确认复原。
 *
 * <p>测试顺序用 {@code @Order} 钉死：各组共享同一个库，乱序会让幂等/恢复计数互相污染。
 */
@Tag("integration")
@DisplayName("MO-M7b-2b 网关八组 + M7h 组9/10 + M10c 组11/12 + M10d 组13/14 + 卡M10启用段 组15 + 卡M11 组16/组17/组18（专属 mall 容器 + CLI 灌 ops 用户脚本 + 直构网关）")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OpsRepairGatewayIT {

    private static final String TABLE_SCRIPT = "upgrade-ops-tables.sql";
    private static final String USER_SCRIPT = "upgrade-ops-user.sql";
    private static final String PWD_PLACEHOLDER = "'<运行时注入>'";
    private static final String PRECHECK_SECRET = "it-m7b2b-precheck-secret-placeholder-not-a-secret";
    private static final String ACTION = "reconcile_order_payment";
    /** L1 免审批档动作：`approval_required=false` / `risk_level=1` 的券归还动作。 */
    private static final String ACTION_COUPON = "return_coupon_by_order";
    /** L1 免审批档动作：`approval_required=false` / `risk_level=1` 的秒杀余量重推动作（执行口在本模块内）。 */
    private static final String ACTION_SECKILL = "reconcile_seckill_stock";
    /** 本 IT 的 Redis 命名空间（喂给 service 与 verifier 的 `redis.database` 键，两边必须同值＝同批键）。 */
    private static final String SECKILL_NAMESPACE = "it-m11-seckill-ns";
    /** 异步动作 `replay_es_sync_failure`（执行口 = admin 自己的 internal 口）。 */
    private static final String ACTION_ES_SYNC = "replay_es_sync_failure";
    /** 批量动作 `run_timeout_cancel_sweep`（执行口 = portal 的受控 internal 口）。 */
    private static final String ACTION_SWEEP = "run_timeout_cancel_sweep";
    /** 库存锁定账修复动作，判定集 L1/E，L2（需审批）。 */
    private static final String ACTION_LEDGER = "reconcile_stock_lock_ledger";
    /** 夹具专用号段（避开 sku 98/102 这两行数据里刻意保留的原始记录，也不与 seedOrder() 的号段重叠）。 */
    private static final long LEDGER_SKU = 990_201L;
    private static final long LEDGER_ORDER = 990_301L;
    /** 反证用例锚点：注册表里 `enabled=false`（`status=l3_forbidden`）的动作。
     *  不要换成 {@code reconcile_receive_status}：它已改为 {@code enabled=true}，用它会让禁用档用例误判为放行。
     *  沿革：原锚点 {@code reconcile_refund_status} 于 2026-10-28（MO-R9）按用户口径翻 enabled，同日换锚。 */
    private static final String ACTION_DISABLED = "close_refund_request";
    /** 反证用例锚点：不在 `document/ops/actions.yaml` 里的动作名（注册 ≠ 允许执行）。 */
    private static final String ACTION_UNKNOWN = "not_a_registered_action";

    /** 已启用但网关无执行器的动作（`flag_low_stock`：registry `enabled=true` / `status=readonly`）。 */
    private static final String ACTION_NO_EXECUTOR = "flag_low_stock";
    /** 已支付订单关闭动作（portal 侧写口 + 判定集 C1）。 */
    private static final String ACTION_CLOSE_PAID_ORDER = "close_paid_order";
    /** 收货状态修复动作（portal 侧 CAS + 判定集 R1/R2）。 */
    private static final String ACTION_RECEIVE_STATUS = "reconcile_receive_status";
    private static final String AMOUNT = "10.00";

    /** portal 侧 4xx 契约信封的真实形状（`InternalOpsReconcileController.envelope`：{@code {code,message,data}}）。 */
    private static final String REJECT_409_ENVELOPE = "{\"code\":409,\"message\":\"CAS_ZERO_ROW\","
            + "\"data\":{\"code\":\"CONCURRENT_STATE_CHANGE\",\"failed\":[\"CAS_ZERO_ROW\"],"
            + "\"detail\":{\"message\":\"state changed concurrently\"}}}";

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mall")
            .withUsername("mall_it")
            .withPassword("mall_it")
            .withUrlParam("allowMultiQueries", "true");

    /** 秒杀余量重推动作要**真 Redis**（Testcontainers `redis:7`，不使用本机共享的 cm-redis 实例）。 */
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);

    /**
     * 夹具脚本（顺序不能换）：与 {@code AdminItMiddleware.SCHEMA_SCRIPTS} 逐条同序，
     * 尾部额外挂 {@code upgrade-comment-ai-fail.sql}（ops 用户脚本的前置断言点名要求该表在位）+ {@code upgrade-ops-tables.sql}。
     */
    private static final List<String> SCHEMA_SCRIPTS = List.of(
            "mall.sql", "upgrade-seckill.sql", "upgrade-comment.sql", "upgrade-payment.sql",
            "upgrade-return-tracking.sql", "upgrade-es-sync-fail.sql", "upgrade-cms-help.sql",
            "upgrade-t54.sql", "upgrade-comment-suspicion.sql",
            "upgrade-t55.sql", "upgrade-t56.sql", "upgrade-t57.sql",
            "upgrade-comment-ai-fail.sql",
            "upgrade-ops-tables.sql");

    private static final AtomicInteger STUB_ORDER = new AtomicInteger(95_600_000);
    private static final AtomicInteger SEED = new AtomicInteger(5_000);

    private static DataSource dataSource;
    private static OpsRepairVerifier verifier;
    private static StubPortal portal;
    private static OpsRepairGateway gateway;
    private static StringRedisTemplate redis;
    private static LettuceConnectionFactory redisFactory;
    private static SeckillStockAdminService seckillService;
    private static ProductIndexSyncService esReplayService;
    private static StubSearchIndexClient esIndexStub;
    private static String rootPw;
    private static String readerPwd;
    private static String writerPwd;
    private static String writerAdminPwd;
    private static String definerPwd;
    private static boolean provisioned;

    // ------------------------------------------------------------------
    // 起容器 + 灌业务表 + CLI 灌 ops 用户脚本
    // ------------------------------------------------------------------

    @BeforeAll
    static synchronized void provision() {
        if (provisioned) {
            return;
        }
        MYSQL.start();
        REDIS.start();
        try {
            applyBusinessSchema();
            applyUserScriptWithFreshPasswords();
        } catch (SQLException | java.io.IOException e) {
            throw new IllegalStateException("网关守卫容器初始化失败（" + e.getClass().getSimpleName() + "）："
                    + e.getMessage(), e);
        }
        dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource(MYSQL.getJdbcUrl(), "root", rootPw);
        redis = redisTemplate();
        esIndexStub = new StubSearchIndexClient();
        verifier = new OpsRepairVerifier(dataSource, redis, SECKILL_NAMESPACE, esIndexStub);
        seckillService = seckillService(dataSource, redis);
        // 默认用「会排空」的替身重放口（正向用例）；反证用例（见组17）另建一枚「不排空」的
        esReplayService = new StubEsReplayService(true);
        portal = new StubPortal(dataSource);
        // recoveryLeaseSeconds=1 ⇒ 租约 1 秒可过期；recovery-scan-seconds 给 86400（构造期 delay=0 先扫一次，
        // 那一刻库里无种子 ⇒ 无候选，之后 24h 内不再自扫，把「谁扫」完全交给用例显式调用）。
        gateway = new OpsRepairGateway(dataSource, verifier, portal, registry(), seckillService, esReplayService,
                noopOrderService(), noopReturnApplyService(), 30, 1, 86_400L, 300L, PRECHECK_SECRET);
        provisioned = true;
    }

    /**
     * 真 Redis 模板（形制抄 {@code AdminLoginRateLimiterIT#probeTemplate}）：本 IT **不注 Spring 上下文**
     * ⇒ 自己起 `redis:7` 再直连；`redis.database` 的等价物是本 IT 自定的 {@link #SECKILL_NAMESPACE}。
     */
    private static StringRedisTemplate redisTemplate() {
        RedisStandaloneConfiguration cfg =
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379));
        redisFactory = new LettuceConnectionFactory(cfg);
        redisFactory.afterPropertiesSet();
        StringRedisTemplate t = new StringRedisTemplate(redisFactory);
        t.afterPropertiesSet();
        return t;
    }

    /**
     * 真 `SeckillStockAdminServiceImpl`：DAO 走**生产** MyBatis 映射文件
     * （`classpath:dao/SeckillStockAdminDao.xml`，不手抄第二份 SQL，避免与生产实现漂移），
     * 另两个依赖（redis 模板 / `redis.database` 命名空间）用 `ReflectionTestUtils` 注入（与
     * {@code SeckillStockRemainingReadTest} 同一手法）。
     */
    private static SeckillStockAdminService seckillService(DataSource ds, StringRedisTemplate t) {
        try {
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(ds);
            factory.setMapperLocations(new PathMatchingResourcePatternResolver()
                    .getResources("classpath:dao/SeckillStockAdminDao.xml"));
            SqlSessionFactory sessionFactory = factory.getObject();
            SeckillStockAdminDao dao = new SqlSessionTemplate(sessionFactory).getMapper(SeckillStockAdminDao.class);
            SeckillStockAdminServiceImpl svc = new SeckillStockAdminServiceImpl();
            ReflectionTestUtils.setField(svc, "stockDao", dao);
            ReflectionTestUtils.setField(svc, "redisTemplate", t);
            ReflectionTestUtils.setField(svc, "namespace", SECKILL_NAMESPACE);
            return svc;
        } catch (Exception e) {
            throw new IllegalStateException("秒杀真实服务装配失败（MyBatis 映射装载）：" + e.getMessage(), e);
        }
    }

    /**
     * {@code OmsOrderService} 的 fail-loud 桩：本测试直构网关只是为了测分派/终态回写/恢复逻辑，
     * 不应触发订单服务的执行件 —— 一旦有用例真的走到它，立刻抛而不是静默返回假成功。
     */
    private static OmsOrderService noopOrderService() {
        return noopProxy(OmsOrderService.class);
    }

    /** {@code OmsOrderReturnApplyService} 的 fail-loud 桩（同上纪律：被调用即抛）。 */
    private static OmsOrderReturnApplyService noopReturnApplyService() {
        return noopProxy(OmsOrderReturnApplyService.class);
    }

    /** 通用 fail-loud 代理：任何方法被调用即抛（本 IT 不触发直调型执行件）。 */
    private static <T> T noopProxy(Class<T> iface) {
        return iface.cast(java.lang.reflect.Proxy.newProxyInstance(
                iface.getClassLoader(), new Class<?>[]{iface},
                (p, m, a) -> {
                    throw new UnsupportedOperationException("本 IT 不触发 " + iface.getSimpleName() + "." + m.getName());
                }));
    }

    /**
     * 动作注册表（唯一数据来源）：网关的注册表守卫依赖它 ⇒ 直构网关时必须显式装载同一份 `document/ops/actions.yaml`
     * （候选路径的解析方式同 {@link #readSql(String)}；不在测试里内置第二份清单）。
     */
    private static ActionRegistry registry() {
        for (Path candidate : List.of(Paths.get("..", "document", "ops", "actions.yaml"),
                Paths.get("document", "ops", "actions.yaml"))) {
            if (Files.isRegularFile(candidate)) {
                return ActionRegistry.fromFile(candidate);
            }
        }
        throw new IllegalStateException("找不到动作注册表 document/ops/actions.yaml（surefire 工作目录是模块目录还是仓库根？）");
    }

    @AfterAll
    static void teardown() {
        if (gateway != null) {
            gateway.shutdown();
        }
        if (redisFactory != null) {
            redisFactory.destroy();
        }
        if (REDIS.isRunning()) {
            REDIS.stop();
        }
        readerPwd = null;
        writerPwd = null;
        writerAdminPwd = null;
        definerPwd = null;
        rootPw = null;
    }

    /** 业务表 + ops 九表：授权与存储过程引用的对象必须真实存在，否则 MySQL 1146（表不存在）会让用例因环境失败、盖住真实断言。 */
    private static void applyBusinessSchema() throws SQLException, java.io.IOException {
        try (Connection c = root(); Statement s = c.createStatement()) {
            for (String script : SCHEMA_SCRIPTS) {
                s.execute(readSql(script));
                while (s.getMoreResults() || s.getUpdateCount() != -1) {
                    // 排空多结果集（与共享夹具同一条处理）
                }
            }
            try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM information_schema.tables"
                    + " WHERE table_schema='mall' AND table_name IN ('ops_repair_execution','pms_comment_ai_fail_log')")) {
                rs.next();
                assertThat(rs.getInt(1)).as("ops 表 + §0 点名表在位（真源=%s）", SCHEMA_SCRIPTS).isEqualTo(2);
            }
        }
    }

    /**
     * root 候选口令（Testcontainers 的 MySQL 镜像 root 口令取值随版本不同，照 {@code AiQueryGateAuditIT} 试两条）。
     * 两个候选都不通 ⇒ fail-loud，不退回应用账号。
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

    /** 替换 4 处 {@code SET @ops_*_pwd} 后，走容器内真 mysql CLI 喂 stdin（含 {@code DELIMITER $$}，JDBC 整份灌必炸）。 */
    private static void applyUserScriptWithFreshPasswords() throws SQLException, java.io.IOException {
        if (readerPwd == null) {
            readerPwd = randomSecret();
            writerPwd = randomSecret();
            writerAdminPwd = randomSecret();
            definerPwd = randomSecret();
        }
        String script = readSql(USER_SCRIPT);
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
        assertThat(Pattern.compile("(?m)^SET\\s+@ops_\\w+_pwd\\s*=\\s*" + Pattern.quote(PWD_PLACEHOLDER))
                .matcher(injected).find()).as("四处 SET 都换完后不该再有未替换的 SET 行").isFalse();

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
        // 前置校验：十个存储过程 + 一个函数必须真在容器里建起来（脚本前置段创建的临时对象此时应已 DROP）
        // 计数沿革：6+1 → 7+1（MO-D104-5 ops_request_cancel）→ 10+1（2026-10-26 补登记
        // ops_run_append_evidence / ops_run_draft_plan / ops_detect_upsert_incident 三枚，
        // 见 原数据库设计 03 §5.1 对象清单；此前断言没跟，provision 必红）
        assertThat(scalarLong("SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='mall'"))
                .as("容器内例程总数（10 过程 + 1 函数；MO-D104-5 起 7+1，2026-10-26 补登记 3 枚）").isEqualTo(11);
    }

    // ------------------------------------------------------------------
    // 八组行为用例
    // ------------------------------------------------------------------

    /** 组 1：批准 → 执行成功 → 独立验证器以 DB 读数判 VERIFIED → 计划 RESOLVED + 事件 RESOLVED。 */
    @Test
    @Order(1)
    @DisplayName("组1 批准后执行成功：execution=VERIFIED、计划=7、incident=4、outcome_code=RECONCILED")
    void approvedPlanExecuteIsVerifiedByDbReadingsAndResolves() {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;
        long[] ctx = newApprovedPlan(2);
        long orderId = ctx[0];
        long incidentId = ctx[1];
        long planId = ctx[2];

        int stubBefore = portal.calls.get();
        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-A", "idem-1", "req-1");
        assertThat(out.code).as("已受理 = 202（≠ 修复成功）").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(out.executionId).as("必须落一条执行记录").isNotNull();
        long execId = out.executionId;
        String verifyJson = readExec(execId, "verify_result");
        assertThat(out.executionStatus).as("终态已回写：VERIFIED(4)；verify_result=%s", verifyJson)
                .isEqualTo(OpsRepairGateway.EXEC_VERIFIED);
        assertThat(out.outcomeCode).as("Outcome.accepted 恒把 outcomeCode 置 null ⇒ 业务结果码必须读库").isNull();
        // 正向对照：证明桩真被调用过（否则「执行成功」读出来跟「压根没调」一样）
        assertThat(portal.calls.get()).as("桩 portal 被调用恰一次").isEqualTo(stubBefore + 1);
        assertThat(readExec(execId, "status")).as("execution 终态").isEqualTo("4");
        assertThat(readExec(execId, "outcome_code")).as("业务结果码（读库，⛔ 不读 Outcome）").isEqualTo("RECONCILED");
        assertThat(readExec(execId, "fence")).as("一次执行只有 0 号 fence（无恢复介入）").isEqualTo("0");
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planId)).as("计划 RESOLVED(7)").isEqualTo(7);
        assertThat(scalarLong("SELECT status FROM ops_incident WHERE id=" + incidentId)).as("incident RESOLVED(4)").isEqualTo(4);

        // 独立验证器以 DB 读数重判（与网关同一份读数，但这里是直接调用的旁证）
        String serviceKey = planId + ":" + ACTION + ":1";
        OpsRepairVerifier.Result vr = verifier.verify(orderId, execId, serviceKey);
        assertThat(vr.conclusion).as("重读不变量 ⇒ VERIFIED").isEqualTo(OpsRepairVerifier.VERIFIED);
        assertThat(vr.readings).extracting(r -> r.invariantId)
                .as("有效判定集恰为 V1/V2/V4/V5/V6").containsExactly("V1", "V2", "V4", "V5", "V6");
        assertThat(vr.readings).as("每条都 pass").allMatch(r -> "pass".equals(r.pass));
    }

    /** 组 2：同键二次 execute 幂等（同 execution_id / 桩不再调）；异键 ⇒ 409 OPS_EXECUTION_CONFLICT。 */
    @Test
    @Order(2)
    @DisplayName("组2 幂等：同键返回已有 execution 且桩调用不增；异键 409 OPS_EXECUTION_CONFLICT")
    void secondExecuteIsIdempotentAndForeignKeyConflicts() {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;
        long[] ctx = newApprovedPlan(2);
        long planId = ctx[2];

        int stubBefore = portal.calls.get();
        OpsRepairGateway.Outcome first = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-B", "idem-2a", "req-2a");
        assertThat(first.code).isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(portal.calls.get()).as("首执行桩调用 1 次").isEqualTo(stubBefore + 1);
        long execId = first.executionId;
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + planId))
                .as("该计划恰一条执行").isEqualTo(1);

        OpsRepairGateway.Outcome second = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-B", "idem-2b", "req-2b");
        assertThat(second.code).as("同键二次 ⇒ 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(second.executionId).as("返回同一条 execution（⛔ 不回执行）").isEqualTo(execId);
        assertThat(portal.calls.get()).as("幂等命中 ⇒ 桩调用不增").isEqualTo(stubBefore + 1);
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + planId))
                .as("执行计数不增").isEqualTo(1);

        // 异键：另起一个 APPROVED 计划 + 夹具直插一条「异键」执行行（租约远景，避免被恢复扫描捡走）
        long[] ctx2 = newApprovedPlan(2);
        long planId2 = ctx2[2];
        long orderId2 = ctx2[0];
        insertExecutionFixture(planId2, orderId2, planId2 + ":" + ACTION + ":99", "NOW() + INTERVAL 1 HOUR");
        OpsRepairGateway.Outcome conflict = gateway.execute(planId2, 1, validPrecheck(planId2, 1),
                "actor-B", "idem-2c", "req-2c");
        assertThat(conflict.code).as("异键 ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(conflict.resultCode).as("具名冲突码").isEqualTo("OPS_EXECUTION_CONFLICT");
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + planId2))
                .as("异键分支不新建第二条执行").isEqualTo(1);
    }

    /** 组 3：审批窗内 incident 已离场 ⇒ 执行返回 OPS_PLAN_STALE、计划转 STALE、不落地执行。 */
    @Test
    @Order(3)
    @DisplayName("组3 STALE：incident 离场 ⇒ OPS_PLAN_STALE、计划=10、零执行")
    void staleIncidentBlocksExecutionWithoutCreatingExecution() {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;
        long[] ctx = newApprovedPlan(2);
        long incidentId = ctx[1];
        long planId = ctx[2];
        int stubBefore = portal.calls.get();
        update("UPDATE ops_incident SET status=4 WHERE id=" + incidentId);

        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-C", "idem-3", "req-3");
        assertThat(out.code).as("失效 ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(out.resultCode).as("具名失效码").isEqualTo("OPS_PLAN_STALE");
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planId)).as("计划转 STALE(10)").isEqualTo(10);
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + planId)).as("不落地执行").isEqualTo(0);
        assertThat(portal.calls.get()).as("STALE 分支不调 portal（零副作用）").isEqualTo(stubBefore);
    }

    /** 组 4：portal 回 200 但没真写库 ⇒ 网关不拿 HTTP 200 判成功，验证器判 FAILED ⇒ 计划 FAILED。 */
    @Test
    @Order(4)
    @DisplayName("组4 验证分离：portal 200 但不写库 ⇒ execution=FAILED、outcome=NOT_EFFECTIVE、计划=8")
    void verifierJudgesByDbReadingsNotByPortalHttpSuccess() {
        portal.behavior = StubPortal.Behavior.NO_EFFECT;
        long[] ctx = newApprovedPlan(2);
        long planId = ctx[2];

        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-D", "idem-4", "req-4");
        assertThat(out.code).as("受理仍 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(out.executionStatus).as("但验证器以 DB 读数判 FAILED(5)").isEqualTo(OpsRepairGateway.EXEC_FAILED);
        assertThat(readExec(out.executionId, "outcome_code")).as("结果码（读库）").isEqualTo("NOT_EFFECTIVE");
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planId)).as("计划 FAILED(8)").isEqualTo(8);
    }

    /** 组 5：L3 计划（已是 APPROVED）⇒ execute 返回 423，零执行、不调 portal。 */
    @Test
    @Order(5)
    @DisplayName("组5 L3：risk_level=3 ⇒ 423 OPS_RISK_FORBIDDEN、零执行")
    void level3PlanIsRefusedWith423() {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;
        long[] ctx = newApprovedPlan(3);
        long planId = ctx[2];
        int stubBefore = portal.calls.get();

        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-E", "idem-5", "req-5");
        assertThat(out.code).as("L3 ⇒ 423").isEqualTo(OpsRepairGateway.CODE_RISK_FORBIDDEN);
        assertThat(out.resultCode).as("具名风险码").isEqualTo("OPS_RISK_FORBIDDEN");
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + planId)).as("零执行").isEqualTo(0);
        assertThat(portal.calls.get()).as("L3 分支不调 portal").isEqualTo(stubBefore);
    }

    /**
     * 组 6：职责分离——执行人 == 审批人 ⇒ 409 OPS_EXECUTOR_IS_APPROVER、零执行。
     * <p>守卫失效自检：摘掉 {@code OpsRepairGateway.execute()} 第 290~294 行的职责分离守卫 ⇒ 本组恰好失败。
     */
    @Test
    @Order(6)
    @DisplayName("组6 职责分离：执行人=审批人 ⇒ 409 OPS_EXECUTOR_IS_APPROVER（变异靶）")
    void executorMustDifferFromApprover() {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;
        long[] ctx = newApprovedPlan(2, "actor-A");
        long planId = ctx[2];
        int stubBefore = portal.calls.get();

        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-A", "idem-6", "req-6");
        assertThat(out.code).as("执行人=审批人 ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(out.resultCode).as("具名分离码").isEqualTo("OPS_EXECUTOR_IS_APPROVER");
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + planId)).as("零执行").isEqualTo(0);
        assertThat(portal.calls.get()).as("分离分支不调 portal").isEqualTo(stubBefore);
    }

    /** 组 7：portal 成功 + 响应丢失 ⇒ 执行转 RECOVERING；租约过期后完整复查写终态，且无第二次副作用。 */
    @Test
    @Order(7)
    @DisplayName("组7 响应丢失恢复：转 RECOVERING → 租约过期后复查得 RECONCILED、回执仍恰一条")
    void lostResponseEntersRecoveringAndRecoversWithoutSecondSideEffect() throws Exception {
        portal.behavior = StubPortal.Behavior.COMMIT_THEN_THROW;
        long[] ctx = newApprovedPlan(2);
        long orderId = ctx[0];
        long planId = ctx[2];

        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-F", "idem-7", "req-7");
        assertThat(out.code).as("受理 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(out.executionStatus).as("响应丢失 ⇒ RECOVERING(3)，⛔ 不判失败").isEqualTo(OpsRepairGateway.EXEC_RECOVERING);
        long execId = out.executionId;
        String serviceKey = planId + ":" + ACTION + ":1";
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_reconcile_receipt WHERE idempotency_key=" + q(serviceKey)))
                .as("副作用已提交（回执恰一条）").isEqualTo(1);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planId)).as("计划仍 EXECUTING(5)").isEqualTo(5);

        // 等库侧自己判定「租约已过期」再恢复：recovery_lease_until 是 DATETIME(0)（秒截断），
        // 固定 sleep 会落在秒边界上、让 `lease < NOW()` 恰好仍为假 ⇒ 以库读数为准，上限 10 s。
        long waitDeadline = System.currentTimeMillis() + 10_000L;
        while (scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE id=" + execId
                + " AND recovery_lease_until < NOW()") == 0L) {
            assertThat(System.currentTimeMillis()).as("等租约过期不超过 10 s").isLessThan(waitDeadline);
            TimeUnit.MILLISECONDS.sleep(200L);
        }
        int claimed = gateway.recoverExpired("worker-it-1", "manual");
        assertThat(claimed).as("领取到该条过期执行（≥1；同库可能还有别的过期非终态）；exec status=%s lease=%s dbNow=%s verify=%s",
                        readExec(execId, "status"), readExec(execId, "recovery_lease_until"),
                        scalar("SELECT NOW()"), readExec(execId, "verify_result"))
                .isGreaterThanOrEqualTo(1);
        assertThat(readExec(execId, "status")).as("复查收口 ⇒ VERIFIED(4)").isEqualTo("4");
        assertThat(readExec(execId, "outcome_code")).as("复查得 RECONCILED").isEqualTo("RECONCILED");
        assertThat(readExec(execId, "fence")).as("领取过一次 ⇒ fence 进 1").isEqualTo("1");
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planId)).as("计划 RESOLVED(7)").isEqualTo(7);
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_reconcile_receipt WHERE idempotency_key=" + q(serviceKey)))
                .as("复查不制造第二次副作用：回执仍恰一条").isEqualTo(1);
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + orderId)).as("订单已支付").isEqualTo(1);
    }

    /** 组 8：恢复扫描领取超时 EXECUTING；双 worker 竞争只有一个；迟到的执行请求返回实际终态不回放。 */
    @Test
    @Order(8)
    @DisplayName("组8 恢复扫描：领取+双 worker 单获+迟到请求返回终态不回放")
    void recoveryScanClaimsExpiredExecutingAndLateRequestReturnsTerminalState() throws Exception {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;

        // (a) 种一条租约已过期的 EXECUTING（订单已付 + 回执已写）⇒ 恢复扫描领取并按 DB 读数写终态
        long[] seedA = seedExpiredExecuting();
        long planA = seedA[0];
        long execA = seedA[1];
        int callsA = portal.calls.get();
        int claimedA = gateway.recoverExpired("worker-it-scan", "scheduled");
        assertThat(claimedA).as("扫描领取（≥1）").isGreaterThanOrEqualTo(1);
        assertThat(readExec(execA, "status")).as("扫到的目标被收口 ⇒ VERIFIED(4)；verify_result=%s",
                readExec(execA, "verify_result")).isEqualTo("4");
        assertThat(readExec(execA, "outcome_code")).isEqualTo("RECONCILED");
        assertThat(readExec(execA, "fence")).as("领取 ⇒ fence=1").isEqualTo("1");
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planA)).as("计划 RESOLVED(7)").isEqualTo(7);
        assertThat(portal.calls.get()).as("恢复不调 portal（无第二次副作用）").isEqualTo(callsA);

        // (b) 双 worker 并发领取同一条：恰一个 202，另一个 409；获胜者 fence=1
        long[] seedB = seedExpiredExecuting();
        long planB = seedB[0];
        long execB = seedB[1];
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        OpsRepairGateway.Outcome[] results = new OpsRepairGateway.Outcome[2];
        Thread t1 = new Thread(() -> recoverEntry(results, 0, execB, "w1", start, done));
        Thread t2 = new Thread(() -> recoverEntry(results, 1, execB, "w2", start, done));
        t1.start();
        t2.start();
        start.countDown();
        assertThat(done.await(60, TimeUnit.SECONDS)).as("双线程都在时限内返回").isTrue();
        long accepted = 0;
        for (OpsRepairGateway.Outcome r : results) {
            assertThat(r).isNotNull();
            if (r.code == OpsRepairGateway.CODE_ACCEPTED) {
                accepted++;
            } else {
                assertThat(r.resultCode).as("落败者给具名未领到码").isEqualTo("OPS_RECOVERY_NOT_CLAIMED");
            }
        }
        assertThat(accepted).as("双 worker 只有一个拿到授权（授权收回点唯一）").isEqualTo(1);
        assertThat(readExec(execB, "fence")).as("只被领取一次 ⇒ fence=1").isEqualTo("1");
        assertThat(readExec(execB, "status")).as("获胜者已收口 ⇒ VERIFIED(4)").isEqualTo("4");

        // (c) 恢复完成后，迟到的执行请求 ⇒ 返回执行实际终态（202 + 已有 execution），桩不再调
        int callsC = portal.calls.get();
        OpsRepairGateway.Outcome late = gateway.execute(planB, 1, validPrecheck(planB, 1),
                "actor-late", "idem-late", "req-late");
        assertThat(late.code).as("迟到请求仍 202（幂等命中）").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(late.executionId).as("返回已有 execution（不回放）").isEqualTo(execB);
        assertThat(late.executionStatus).as("返回实际终态 VERIFIED(4)").isEqualTo(OpsRepairGateway.EXEC_VERIFIED);
        assertThat(portal.calls.get()).as("不回放 ⇒ 桩不再调").isEqualTo(callsC);
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + planB))
                .as("仍恰一条执行").isEqualTo(1);
    }

    private static void recoverEntry(OpsRepairGateway.Outcome[] out, int idx, long execId, String worker,
                                     CountDownLatch start, CountDownLatch done) {
        try {
            start.await();
            out[idx] = gateway.recover(execId, worker, "duel");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            done.countDown();
        }
    }

    // ------------------------------------------------------------------
    // 组 9/组 10：portal 4xx 契约信封的用例
    // ------------------------------------------------------------------

    /**
     * 组 9：portal 返 **4xx 契约信封**（明确拒执）⇒ 执行落 {@code EXEC_FAILED} 并按库读数写终态，
     * 不得被误判成「响应丢失」转 {@code RECOVERING}。
     *
     * <p>正向对照（同一测试内，证明「不落 RECOVERING」的断言有区分力）：组 7 的真异常（副作用已提交、响应丢失）
     * 确实落 {@code RECOVERING(3)} 且写 {@code recovery_owner}。
     */
    @Test
    @Order(9)
    @DisplayName("组9 portal 409 契约信封 ⇒ 执行 EXEC_FAILED 收口（⛔ 不转 RECOVERING）")
    void portalContractRejectionIsExplicitFailureNotLostResponse() {
        portal.behavior = StubPortal.Behavior.CONTRACT_REJECT_409;
        long[] ctx = newApprovedPlan(2);
        long orderId = ctx[0];
        long incidentId = ctx[1];
        long planId = ctx[2];

        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-J", "idem-9", "req-9");
        long execId = out.executionId;
        String serviceKey = planId + ":" + ACTION + ":1";

        assertThat(out.code).as("受理 202（≠ 修复成功）").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(out.executionStatus)
                .as("🔴 明确拒执 ⇒ EXEC_FAILED(5)；⛔ 不是 RECOVERING(3)（7f-D 的原缺陷形状）")
                .isEqualTo(OpsRepairGateway.EXEC_FAILED);
        assertThat(readExec(execId, "status")).as("库侧执行终态 = FAILED(5)").isEqualTo("5");
        assertThat(readExec(execId, "recovery_owner")).as("⛔ 未进恢复窗：无 recovery_owner（组7 那形状才写它）")
                .isNull();
        assertThat(readExec(execId, "outcome_code")).as("四分结论 = NOT_EFFECTIVE（未生效）").isEqualTo("NOT_EFFECTIVE");
        assertThat(readExec(execId, "error_code")).as("error_code 记 portal body.code").isEqualTo("409");
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planId)).as("计划 FAILED(8)").isEqualTo(8);
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + orderId)).as("订单未被改动（仍待付款 0）").isEqualTo(0);
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_reconcile_receipt WHERE idempotency_key=" + q(serviceKey)))
                .as("portal 未提交 ⇒ 零回执").isEqualTo(0);

        String detail = scalar("SELECT detail FROM ops_audit_event WHERE incident_id=" + incidentId
                + " AND event_key=" + q("exec:" + execId + ":failure:0"));
        assertThat(detail).as("失败审计在库（event_key 带 fence）").isNotNull();
        assertThat(detail).as("审计 detail 记 portal_body_code=409（明确拒执的一手证据）")
                .contains("portal_body_code").contains("409");
        assertThat(portal.calls.get()).as("0 重试 ⇒ 桩被调用恰一次").isGreaterThanOrEqualTo(1);
    }

    /**
     * 组 10（解码器边界）：{@code portalOpsErrorDecoder} **只认**「4xx + 契约信封」；
     * 非信封体与 5xx 一律交默认解码器（⇒ 网关仍按「响应丢失」处理）。
     * 防一刀切——把什么都当「契约拒执」等于把真异常也吃掉。
     */
    @Test
    @Order(10)
    @DisplayName("组10 解码器阳性对照：4xx 信封⇒受控异常；非信封/5xx⇒默认 FeignException")
    void portalOpsErrorDecoderClaimsOnlyFourXxContractEnvelopes() {
        Exception envelope = decodePortalResponse(409, REJECT_409_ENVELOPE);
        assertThat(envelope).as("4xx + 契约信封 ⇒ 受控异常")
                .isInstanceOf(PortalOpsClient.ContractRejectionException.class);
        assertThat(((PortalOpsClient.ContractRejectionException) envelope).contractBody().get("code"))
                .as("解出的信封与 200 成功体同形（网关按同一个 code 判成败）").isEqualTo(409);

        assertThat(decodePortalResponse(409, "<html><body>proxy error</body></html>"))
                .as("非信封体 ⇒ ⛔ 不吞：仍交默认解码器（裸 FeignException ⇒ 走「响应丢失」）")
                .isInstanceOf(feign.FeignException.class)
                .isNotInstanceOf(PortalOpsClient.ContractRejectionException.class);

        assertThat(decodePortalResponse(500, REJECT_409_ENVELOPE))
                .as("5xx ⇒ 保守仍按「响应丢失」（可能已部分提交）")
                .isNotInstanceOf(PortalOpsClient.ContractRejectionException.class);
    }

    // ------------------------------------------------------------------
    // 组 11/组 12：「禁用档不可执行」在执行侧（网关）的独立复核
    // ------------------------------------------------------------------

    /**
     * 组 11：执行侧**独立**复核注册表 —— 计划已推到 {@code APPROVED(4)}、{@code If-Match} 版本正确、
     * precheck 令牌**真签且未过期**（等于绕过 precheck 那半），仅把 {@code action} 换成「已注册但
     * {@code enabled=false}」⇒ 网关必须自己拒（{@code OPS_ACTION_NOT_EXECUTABLE}）且**零副作用**：
     * 不落 {@code ops_repair_execution}、不调 portal、不改计划状态（保持 4，不误转 STALE）。
     *
     * <p>与 {@code OpsRepairPlanController.precheck} 那半**正交**：那一半管「不给禁用动作签发预检令牌」，
     * 本组证明「即使令牌到手，执行侧也不放行」——缺了这一半，禁用档动作只要绕开 precheck 就能执行。
     *
     * <p>正向对照（同组内 (a)）：同一调用形状、同一夹具、只把 action 换成 {@code enabled=true} 的
     * {@code reconcile_order_payment} ⇒ 真落执行记录并调 portal 恰一次 —— 证「被拒」不是恒真的一句空话。
     *
     * <p>守卫失效自检：摘掉 {@code OpsRepairGateway.execute()} 的注册表复核守卫段 ⇒ 本组与组 12 各失败一格。
     */
    @Test
    @Order(11)
    @DisplayName("组11 执行侧独立复核注册表：enabled=false 动作即使拿到 precheck 令牌也被拒且零副作用")
    void executeRechecksRegistryForDisabledAction() {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;

        // (a) 正向对照：enabled=true 的动作走同一条路 ⇒ 过这道门、真落执行 + 桩恰调一次
        long[] ok = newApprovedPlan(2);
        long okPlan = ok[2];
        int callsBefore = portal.calls.get();
        OpsRepairGateway.Outcome okOut = gateway.execute(okPlan, 1, validPrecheck(okPlan, 1),
                "actor-P", "idem-11a", "req-11a");
        assertThat(okOut.code).as("阳性对照：enabled 动作受理 202（=被这道门放行）").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(okOut.executionId).as("阳性对照：真落一条执行").isNotNull();
        assertThat(portal.calls.get()).as("阳性对照：桩恰被调一次").isEqualTo(callsBefore + 1);

        // (b) 反证：已注册但 enabled=false（candidate）—— 令牌是**真签**的，被拒只可能来自注册表复核
        long[] disabled = newApprovedPlan(2, "human:ops", ACTION_DISABLED);
        long disabledPlan = disabled[2];
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + disabledPlan))
                .as("前置：该计划确为 APPROVED(4)（否则被拒可能来自状态守卫）").isEqualTo(4);
        int callsBeforeDisabled = portal.calls.get();
        OpsRepairGateway.Outcome disabledOut = gateway.execute(disabledPlan, 1, validPrecheck(disabledPlan, 1),
                "actor-P2", "idem-11b", "req-11b");
        assertThat(disabledOut.code).as("enabled=false ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(disabledOut.resultCode).as("具名拒执码（点名是这道守卫拒的，⛔ 不是 STALE/版本不符）")
                .isEqualTo("OPS_ACTION_NOT_EXECUTABLE");
        assertThat(disabledOut.message).as("回显原因：未启用").contains("未启用").contains(ACTION_DISABLED);
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + disabledPlan))
                .as("零副作用：不落执行记录").isEqualTo(0);
        assertThat(portal.calls.get()).as("零副作用：不调 portal").isEqualTo(callsBeforeDisabled);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + disabledPlan))
                .as("零副作用：计划停在 APPROVED(4)（⛔ 不误转 STALE 或任何别的态）").isEqualTo(4);
    }

    /** 组 12：同上的「未注册」半边（注册 ≠ 允许执行的反面）；与组 11 分开成格 ⇒ 两半各自可观察。 */
    @Test
    @Order(12)
    @DisplayName("组12 执行侧独立复核注册表：未注册动作即使拿到 precheck 令牌也被拒且零副作用")
    void executeRechecksRegistryForUnregisteredAction() {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;
        long[] unknown = newApprovedPlan(2, "human:ops", ACTION_UNKNOWN);
        long unknownPlan = unknown[2];
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + unknownPlan))
                .as("前置：该计划确为 APPROVED(4)").isEqualTo(4);
        int callsBefore = portal.calls.get();
        OpsRepairGateway.Outcome out = gateway.execute(unknownPlan, 1, validPrecheck(unknownPlan, 1),
                "actor-P3", "idem-12", "req-12");
        assertThat(out.code).as("未注册 ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(out.resultCode).as("同一个具名拒执码").isEqualTo("OPS_ACTION_NOT_EXECUTABLE");
        assertThat(out.message).as("回显原因：未注册").contains("未注册").contains(ACTION_UNKNOWN);
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + unknownPlan))
                .as("零副作用：不落执行记录").isEqualTo(0);
        assertThat(portal.calls.get()).as("零副作用：不调 portal").isEqualTo(callsBefore);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + unknownPlan))
                .as("零副作用：计划停在 APPROVED(4)").isEqualTo(4);
    }

    /**
     * 组 13：「`schema_version` 进命令摘要」—— 动作 `params_schema.schema_version` 一变，
     * 旧已批准计划的 `approved_command_digest` 必然不匹配 ⇒ 执行时拒 + 转 STALE
     * （即 schema_version 参与摘要计算，形成一条独立于计划状态/版本的校验通道）。
     * 手段 = 取**同一枚真文件** `document/ops/actions.yaml` 只改 `reconcile_order_payment` 这一处版本号、另装一枚
     * 注册表再直构网关走 execute（不硬编第二份清单）。
     */
    @Test
    @Order(13)
    @DisplayName("组13 schema_version 进摘要：注册表改 Schema ⇒ 旧审批摘要不匹配 ⇒ 执行拒 + 转 STALE")
    void registrySchemaVersionChangeInvalidatesApprovedDigest() throws Exception {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;

        // (a) 正向对照：schema_version 未变（=1）⇒ 同一条路照走、摘要相等 ⇒ 受理 202（证明下面那发不是被别的门拒的）
        long[] ok = newApprovedPlan(2);
        long okPlan = ok[2];
        int callsBefore = portal.calls.get();
        OpsRepairGateway.Outcome okOut = gateway.execute(okPlan, 1, validPrecheck(okPlan, 1),
                "actor-S1", "idem-13a", "req-13a");
        assertThat(okOut.code).as("阳性对照：Schema 未变 ⇒ 摘要仍匹配、受理").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(portal.calls.get()).as("阳性对照：桩恰被调一次").isEqualTo(callsBefore + 1);

        // (b) 反证：注册表把该动作 schema_version 1→2（同一枚真文件改一处字节）⇒ 旧摘要（按 v=1 算）必不匹配
        long[] bad = newApprovedPlan(2);
        long badPlan = bad[2];
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + badPlan))
                .as("前置：该计划确为 APPROVED(4)").isEqualTo(4);
        String approvedDigest = scalar("SELECT approved_command_digest FROM ops_repair_plan WHERE id=" + badPlan);
        assertThat(approvedDigest).as("前置：批准摘要已在（⛔ 不是空摘要走另一条门）").hasSize(64);
        int callsBeforeBad = portal.calls.get();

        OpsRepairGateway bumped = new OpsRepairGateway(dataSource, verifier, portal, bumpedRegistry(),
                seckillService, esReplayService, noopOrderService(), noopReturnApplyService(), 30, 1, 86_400L, 300L, PRECHECK_SECRET);
        try {
            OpsRepairGateway.Outcome badOut = bumped.execute(badPlan, 1, validPrecheck(badPlan, 1),
                    "actor-S2", "idem-13b", "req-13b");
            assertThat(badOut.code).as("Schema 变 ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
            assertThat(badOut.resultCode).as("具名失效码（⛔ 不是 OPS_ACTION_NOT_EXECUTABLE）")
                    .isEqualTo("OPS_PLAN_STALE");
            assertThat(badOut.message).as("回显：摘要与批准时不符").contains("摘要");
            assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + badPlan))
                    .as("零副作用：不落执行记录").isEqualTo(0);
            assertThat(portal.calls.get()).as("零副作用：不调 portal").isEqualTo(callsBeforeBad);
            assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + badPlan))
                    .as("计划已转 STALE(10)").isEqualTo(10);
            assertThat(scalar("SELECT approved_command_digest FROM ops_repair_plan WHERE id=" + badPlan))
                    .as("摘要未被改写（⛔ 拒执行不销毁批准事实）").isEqualTo(approvedDigest);
        } finally {
            bumped.shutdown();
        }
    }

    /** 真注册表文件的「`reconcile_order_payment.params_schema.schema_version` 1→2」副本（不手抄第二份清单）。 */
    private static ActionRegistry bumpedRegistry() throws java.io.IOException {
        Path src = null;
        for (Path candidate : List.of(Paths.get("..", "document", "ops", "actions.yaml"),
                Paths.get("document", "ops", "actions.yaml"))) {
            if (Files.isRegularFile(candidate)) {
                src = candidate;
                break;
            }
        }
        if (src == null) {
            throw new IllegalStateException("找不到动作注册表 document/ops/actions.yaml");
        }
        String text = Files.readString(src, StandardCharsets.UTF_8);
        int at = text.indexOf("action_id: reconcile_order_payment");
        assertThat(at).as("真注册表里必须有 reconcile_order_payment（否则本判据无对象）").isGreaterThanOrEqualTo(0);
        int sv = text.indexOf("schema_version: 1", at);
        assertThat(sv).as("该动作块里必须有 schema_version: 1").isGreaterThanOrEqualTo(0);
        String bumped = text.substring(0, sv) + "schema_version: 2"
                + text.substring(sv + "schema_version: 1".length());
        Path tmp = Files.createTempFile("actions-schema-bump-", ".yaml");
        Files.writeString(tmp, bumped, StandardCharsets.UTF_8);
        return ActionRegistry.fromFile(tmp);
    }

    /**
     * 组 14：动作**有网关执行器**才许执行（「注册表启用了」≠「网关会执行它」）。
     * 此前路由隐式写死（网关无条件调 {@code reconcileOrderPayment}）⇒ 多启用一个动作会被**误送到支付端点**。
     * 正向对照 = 示范动作照走 202；反证 = 一枚**已启用**但网关无执行器的动作 ⇒ `OPS_ACTION_NO_EXECUTOR`、零副作用。
     */
    @Test
    @Order(14)
    @DisplayName("组14 动作→执行器路由：注册表启用了但网关无端点 ⇒ OPS_ACTION_NO_EXECUTOR、零副作用")
    void actionWithoutGatewayExecutorIsRefused() {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;

        // (a) 正向对照：有执行器的示范动作照走（证明下面那发不是被别的守卫拦的）
        long[] ok = newApprovedPlan(2);
        long okPlan = ok[2];
        int callsBefore = portal.calls.get();
        OpsRepairGateway.Outcome okOut = gateway.execute(okPlan, 1, validPrecheck(okPlan, 1),
                "actor-E1", "idem-14a", "req-14a");
        assertThat(okOut.code).as("阳性对照：有执行器 ⇒ 受理 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(portal.calls.get()).as("阳性对照：桩恰被调一次").isEqualTo(callsBefore + 1);

        // (b) 反证：`flag_low_stock` 注册表 enabled=true（readonly）但网关无执行器 ⇒ 必须被拦
        assertThat(gateway.schemaVersionOf(ACTION_NO_EXECUTOR))
                .as("前置：注册表认得该动作（有参数契约，⛔ 不是「未注册」那条）").isGreaterThan(0);
        long[] noExec = newApprovedPlan(2, "human:ops", ACTION_NO_EXECUTOR);
        long noExecPlan = noExec[2];
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + noExecPlan))
                .as("前置：该计划确为 APPROVED(4)（⛔ 不是状态守卫拒的）").isEqualTo(4);
        int callsBeforeNoExec = portal.calls.get();
        OpsRepairGateway.Outcome noExecOut = gateway.execute(noExecPlan, 1, validPrecheck(noExecPlan, 1),
                "actor-E2", "idem-14b", "req-14b");
        assertThat(noExecOut.code).as("无执行器 ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(noExecOut.resultCode).as("具名拒执码（⛔ 不是 OPS_ACTION_NOT_EXECUTABLE）")
                .isEqualTo("OPS_ACTION_NO_EXECUTOR");
        assertThat(noExecOut.message).as("回显原因：网关无执行器").contains("执行器");
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + noExecPlan))
                .as("零副作用：不落执行记录").isEqualTo(0);
        assertThat(portal.calls.get()).as("🔴 零副作用：⛔ 不调 portal（否则就是把它误送到支付端点）")
                .isEqualTo(callsBeforeNoExec);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + noExecPlan))
                .as("零副作用：计划停在 APPROVED(4)").isEqualTo(4);
    }

    /**
     * 组 15：L1 免审批边 —— `approval_required=false` / `risk_level=1` 的动作从 `PRECHECKED(2)` **直进**
     * `EXECUTING(5)`（`2→5`），不必经 `APPROVED(4)`；终态仍由**按动作分派**的判定集（券动作 = D1/V6）读库导出。
     *
     * <p><b>(a) 正向对照</b>：券动作 + `risk_level=1` + 名下一张已核销券 ⇒ 202 / execution VERIFIED / 计划 7 / D1 归零
     * （证明「免审批边能真跑」，而不是被别的门挡下后看起来一样）。
     * <b>(b) 反证 1</b>：同一动作但 `risk_level=2` ⇒ 网关侧孪生守卫先拒（`OPS_PLAN_NOT_APPROVED`，报文点名 risk_level）+ 零副作用。
     * <b>(c) 反证 2</b>：**需审批档**（`reconcile_order_payment`）即使计划停在 `PRECHECKED(2)` 也不许执行
     * ⇒ 证「这条边只对 L1 开」、且是否需审批取自注册表（与计划行的 `risk_level` 无关）。
     * <b>(d) 反证 3</b>：远端回 200 但不真写库 ⇒ 判定集 D1 必须报 FAILED（证明 D1 有区分力，不是恒真断言）。
     *
     * <p>守卫失效自检：摘掉 {@code OpsRepairGateway.execute()} 的 `requiredFrom` 分流（把 `2→5` 那半边改回恒 `PLAN_APPROVED`）
     * ⇒ (a) 失败；摘掉 `l1Consistent` 那两行 ⇒ (b) 失败。
     */
    @Test
    @Order(15)
    @DisplayName("组15 L1 免审批边 2→5：券归还直进执行到 VERIFIED；⛔ risk≠1 / 需审批档 / 不写库三种一律被拒或判失败")
    void levelOnePlanExecutesWithoutApprovalAndInvariantsHaveTeeth() {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;

        // (a) 正向对照：L1 券动作（risk_level=1）从 PRECHECKED(2) 直进执行
        long orderId = seedOrder();
        long incidentId = seedIncident();
        long planId = seedCouponPlan(incidentId, 1, orderId);
        long couponId = seedUsedCoupon(orderId);
        driveToPrechecked(planId);
        assertThat(scalarLong("SELECT COUNT(*) FROM sms_coupon_history WHERE order_id=" + orderId + " AND use_status=1"))
                .as("前置：该订单名下确有一张已核销券（否则 D1 恒真、判据没对象）").isEqualTo(1);
        assertThat(scalarLong("SELECT approval_eligible FROM ops_repair_plan WHERE id=" + planId))
                .as("前置：免审批档从不发资格位（⛔ 与批准链无关）").isEqualTo(0);

        int stubBefore = portal.calls.get();
        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-L1", "idem-15a", "req-15a");
        assertThat(out.code).as("免审批档受理 202（≠ 修复成功）").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(out.executionStatus).as("终态 VERIFIED(4)").isEqualTo(OpsRepairGateway.EXEC_VERIFIED);
        assertThat(readExec(out.executionId, "outcome_code")).as("券归还结果码（读库）").isEqualTo("RECONCILED");
        assertThat(portal.calls.get()).as("阳性对照：券执行口恰调一次").isEqualTo(stubBefore + 1);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planId)).as("计划 RESOLVED(7)").isEqualTo(7);
        assertThat(scalarLong("SELECT status FROM ops_incident WHERE id=" + incidentId)).as("incident RESOLVED(4)").isEqualTo(4);
        assertThat(scalarLong("SELECT COUNT(*) FROM sms_coupon_history WHERE order_id=" + orderId + " AND use_status=1"))
                .as("D1：券已回未使用态").isEqualTo(0);
        assertThat(scalar("SELECT order_sn FROM sms_coupon_history WHERE id=" + couponId)).as("order_sn 已清").isNull();
        OpsRepairVerifier.Result vr = verifier.verifyForAction(ACTION_COUPON, orderId, out.executionId,
                planId + ":" + ACTION_COUPON + ":1");
        assertThat(vr.conclusion).as("按动作分派 ⇒ VERIFIED").isEqualTo(OpsRepairVerifier.VERIFIED);
        assertThat(vr.readings).extracting(r -> r.invariantId).as("券动作的判定集恰为 D1/V6").containsExactly("D1", "V6");
        assertThat(vr.readings).as("两条都 pass").allMatch(r -> "pass".equals(r.pass));

        // (b) 反证 1：同一动作、同一入口态，但 risk_level=2 ⇒ 网关侧孪生守卫先拒（数据库侧那条边也只对 risk=1 开）
        long o2 = seedOrder();
        long i2 = seedIncident();
        long p2 = seedCouponPlan(i2, 2, o2);
        driveToPrechecked(p2);
        int calls2 = portal.calls.get();
        OpsRepairGateway.Outcome bad = gateway.execute(p2, 1, validPrecheck(p2, 1), "actor-L2", "idem-15b", "req-15b");
        assertThat(bad.code).as("risk≠1 ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(bad.resultCode).as("具名码").isEqualTo("OPS_PLAN_NOT_APPROVED");
        assertThat(bad.message).as("报文点名 risk_level（⛔ 不是被状态守卫拒的）").contains("risk_level");
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + p2)).as("零副作用：不落执行").isEqualTo(0);
        assertThat(portal.calls.get()).as("零副作用：不调券执行口").isEqualTo(calls2);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + p2)).as("计划停在 PRECHECKED(2)").isEqualTo(2);

        // (c) 反证 2：需审批档（reconcile_order_payment）在 PRECHECKED(2) 上不许执行
        long o3 = seedOrder();
        long i3 = seedIncident();
        long p3 = seedPlan(i3, 1, o3, ACTION);
        driveToPrechecked(p3);
        int calls3 = portal.calls.get();
        OpsRepairGateway.Outcome mix = gateway.execute(p3, 1, validPrecheck(p3, 1), "actor-L3", "idem-15c", "req-15c");
        assertThat(mix.code).as("需审批档 ⇒ 409（口径取自注册表 approval_required，⛔ 与 risk_level 无关）")
                .isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(mix.resultCode).isEqualTo("OPS_PLAN_NOT_APPROVED");
        assertThat(mix.message).as("报文点名所需状态（需 status=4）").contains("status=4");
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + p3)).as("零副作用：不落执行").isEqualTo(0);
        assertThat(portal.calls.get()).as("零副作用：不调支付执行口").isEqualTo(calls3);

        // (d) 反证 3：券执行口回 200 但不真写库 ⇒ D1 必须报 FAILED（判定集有区分力）
        portal.behavior = StubPortal.Behavior.NO_EFFECT;
        long o4 = seedOrder();
        long i4 = seedIncident();
        long p4 = seedCouponPlan(i4, 1, o4);
        seedUsedCoupon(o4);
        driveToPrechecked(p4);
        OpsRepairGateway.Outcome noEffect = gateway.execute(p4, 1, validPrecheck(p4, 1), "actor-L4", "idem-15d", "req-15d");
        assertThat(noEffect.code).as("受理仍 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(noEffect.executionStatus).as("但 D1 未过 ⇒ FAILED(5)").isEqualTo(OpsRepairGateway.EXEC_FAILED);
        assertThat(readExec(noEffect.executionId, "outcome_code")).as("结果码 = NOT_EFFECTIVE").isEqualTo("NOT_EFFECTIVE");
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + p4)).as("计划 FAILED(8)").isEqualTo(8);
        assertThat(scalarLong("SELECT COUNT(*) FROM sms_coupon_history WHERE order_id=" + o4 + " AND use_status=1"))
                .as("券仍未归还（桩没写库，D1 报 FAILED 的前提）").isEqualTo(1);
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;
    }

    /**
     * 组 16：秒杀余量重推 `reconcile_seckill_stock`（注册表 `verifier` 声明的判定 = 「CAS 重推后
     * Redis↔DB 两侧读数相等 + 审计行留下」）—— 首个**执行口就在 mall-admin 内**的动作（不经 portal）。
     *
     * <p><b>(a) 正向对照</b>：真 `SeckillStockAdminServiceImpl`（真 Lua CAS）把 Redis 从故意错误的 50
     * 推到 DB 应然值 93，动作自身审计行留下；判定集 S1/V6 全过 ⇒ execution VERIFIED、计划 7、incident 4。
     * <b>(b) 反证 1</b>：同一动作 `risk_level=2` ⇒ 网关孪生守卫先拒（`PLAN_NOT_APPROVED`，点名 risk_level）+ 零副作用。
     * <b>(c) 反证 2（S1 单独失败）</b>：替身执行口**只写审计行、不动 Redis** ⇒ S1 必报 fail ⇒ FAILED。
     * <b>(d) 反证 3（V6 单独失败）</b>：真服务在 Redis 已等于目标时**提前返回不写审计** ⇒ V6 必报 fail ⇒ FAILED。
     *
     * <p>(c)/(d) 就是「摘一处守卫恰失败」的断言底座：摘掉 S1 的等值比 ⇒ (c) 不再失败；
     * 摘掉 V6 的审计计数 ⇒ (d) 不再失败；摘掉网关 `reconcile_seckill_stock` 执行器分派 ⇒ (a) 报 NO_EXECUTOR。
     */
    @Test
    @Order(16)
    @DisplayName("组16 L1 秒杀余量重推：真 Redis↔DB 收口；risk≠1 被拒；S1/V6 两格各有牙")
    void levelOneSeckillReconcileReadsRedisAndDbAndBothInvariantsHaveTeeth() {
        // (a) 正向对照：真服务
        long[] a = seedSeckillRelation(100, 7);          // DB 应然 = 100 − 7 = 93
        long relA = a[0];
        long sessA = a[1];
        long prodA = a[2];
        long incA = seedIncident();
        long planA = seedSeckillPlan(incA, 1, relA);
        driveToPrechecked(planA);
        seedRedisRemaining(sessA, prodA, "50");          // 故意与 DB 应然值不一致（否则服务提前返回、断言没对象）
        assertThat(scalarLong("SELECT IFNULL(SUM(quantity),0) FROM oms_seckill_purchase WHERE session_id=" + sessA
                + " AND product_id=" + prodA + " AND cancelled=0")).as("前置：已购量 7 ⇒ 应然余量 93").isEqualTo(7);
        int portalBefore = portal.calls.get();

        OpsRepairGateway.Outcome outA = gateway.execute(planA, 1, validPrecheck(planA, 1),
                "actor-K1", "idem-16a", "req-16a");
        assertThat(outA.code).as("免审批档受理 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(outA.executionStatus).as("终态 VERIFIED(4)").isEqualTo(OpsRepairGateway.EXEC_VERIFIED);
        assertThat(readExec(outA.executionId, "status")).as("库侧执行终态 = 4").isEqualTo("4");
        assertThat(readExec(outA.executionId, "outcome_code")).as("结果码 RECONCILED（读库）").isEqualTo("RECONCILED");
        assertThat(readExec(outA.executionId, "order_id")).as("冻结的目标主键 = relation_id（🟠 order_id 列语义=目标主键）")
                .isEqualTo(String.valueOf(relA));
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planA)).as("计划 RESOLVED(7)").isEqualTo(7);
        assertThat(scalarLong("SELECT status FROM ops_incident WHERE id=" + incA)).as("incident RESOLVED(4)").isEqualTo(4);
        assertThat(redis.opsForValue().get(seckillKey(sessA, prodA))).as("Redis 已被 Lua CAS 重推为 DB 应然值 93")
                .isEqualTo("93");
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_seckill_stock_audit WHERE seckill_goods_id=" + relA
                + " AND mode='RECONCILE'")).as("动作自身审计行留下（V6 的判据对象）").isEqualTo(1);
        assertThat(portal.calls.get()).as("🔴 本地动作⛔ 不走 portal 桩").isEqualTo(portalBefore);

        OpsRepairVerifier.Result vrA = verifier.verifyForAction(ACTION_SECKILL, relA, outA.executionId,
                planA + ":" + ACTION_SECKILL + ":1");
        assertThat(vrA.conclusion).as("按动作分派 ⇒ VERIFIED").isEqualTo(OpsRepairVerifier.VERIFIED);
        assertThat(vrA.readings).extracting(r -> r.invariantId).as("秒杀判定集恰为 S1/V6").containsExactly("S1", "V6");
        assertThat(vrA.readings).as("两格都 pass").allMatch(r -> "pass".equals(r.pass));

        // (b) 反证 1：risk_level=2 ⇒ 网关孪生守卫先拒（与数据库侧那条只对 risk=1 开的边互相独立）
        long[] b = seedSeckillRelation(50, 0);
        long relB = b[0];
        long planB = seedSeckillPlan(seedIncident(), 2, relB);
        driveToPrechecked(planB);
        int callsB = portal.calls.get();
        OpsRepairGateway.Outcome outB = gateway.execute(planB, 1, validPrecheck(planB, 1),
                "actor-K2", "idem-16b", "req-16b");
        assertThat(outB.code).as("risk≠1 ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(outB.resultCode).as("具名码").isEqualTo("OPS_PLAN_NOT_APPROVED");
        assertThat(outB.message).as("报文点名 risk_level（⛔ 不是被状态守卫拒的）").contains("risk_level");
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + planB)).as("零副作用：不落执行").isEqualTo(0);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planB)).as("停在 PRECHECKED(2)").isEqualTo(2);
        assertThat(portal.calls.get()).isEqualTo(callsB);

        // (c) 反证 2（S1 单独失败）：替身执行口只写审计行、不动 Redis ⇒ Redis↔DB 不等 ⇒ FAILED
        long[] c = seedSeckillRelation(100, 0);          // DB 应然 = 100
        long relC = c[0];
        long sessC = c[1];
        long prodC = c[2];
        long planC = seedSeckillPlan(seedIncident(), 1, relC);
        driveToPrechecked(planC);
        seedRedisRemaining(sessC, prodC, "40");
        OpsRepairGateway auditOnly = new OpsRepairGateway(dataSource, verifier, portal, registry(),
                new AuditOnlySeckillService(dataSource), esReplayService, noopOrderService(), noopReturnApplyService(), 30, 1, 86_400L, 300L, PRECHECK_SECRET);
        try {
            OpsRepairGateway.Outcome outC = auditOnly.execute(planC, 1, validPrecheck(planC, 1),
                    "actor-K3", "idem-16c", "req-16c");
            assertThat(outC.code).as("受理仍 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
            assertThat(outC.executionStatus).as("S1 未过（Redis 40 ≠ DB 100）⇒ FAILED(5)")
                    .isEqualTo(OpsRepairGateway.EXEC_FAILED);
            assertThat(readExec(outC.executionId, "outcome_code")).as("结果码 NOT_EFFECTIVE").isEqualTo("NOT_EFFECTIVE");
            assertThat(redis.opsForValue().get(seckillKey(sessC, prodC))).as("替身没动 Redis ⇒ 仍 40").isEqualTo("40");
            assertThat(scalarLong("SELECT COUNT(*) FROM oms_seckill_stock_audit WHERE seckill_goods_id=" + relC
                    + " AND mode='RECONCILE'")).as("审计行在 ⇒ V6 过（证明这一格红是 S1 承的重）").isEqualTo(1);
        } finally {
            auditOnly.shutdown();
        }

        // (d) 反证 3（V6 单独失败）：真服务在 Redis 已等于目标时提前返回、不写审计 ⇒ V6 必报 fail
        long[] d = seedSeckillRelation(100, 0);          // DB 应然 = 100
        long relD = d[0];
        long sessD = d[1];
        long prodD = d[2];
        long planD = seedSeckillPlan(seedIncident(), 1, relD);
        driveToPrechecked(planD);
        seedRedisRemaining(sessD, prodD, "100");         // 已等于目标 ⇒ 服务提前返回、不写审计
        OpsRepairGateway.Outcome outD = gateway.execute(planD, 1, validPrecheck(planD, 1),
                "actor-K4", "idem-16d", "req-16d");
        assertThat(outD.code).as("受理仍 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(outD.executionStatus).as("V6 未过（无审计行）⇒ FAILED(5)").isEqualTo(OpsRepairGateway.EXEC_FAILED);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_seckill_stock_audit WHERE seckill_goods_id=" + relD
                + " AND mode='RECONCILE'")).as("提前返回 ⇒ 动作自身审计行为 0（V6 的判据对象）").isEqualTo(0);
        assertThat(redis.opsForValue().get(seckillKey(sessD, prodD))).as("Redis 未被动（仍 100）").isEqualTo("100");
    }

    /**
     * 组 17：`replay_es_sync_failure`（**首个异步动作**）—— 判定集 E1/V6 +
     * 网关的**异步分流**（`ASYNC_ACTIONS` 中的动作结果为 `INCONCLUSIVE` 时不落终态，改走非终态 `RECOVERING` + 租约，
     * 由恢复扫描轮询写入终态；超 `MAX_ASYNC_RECOVERY_ATTEMPTS` 次才转终态 `ESCALATED`）。
     *
     * <p><b>(a) 正向对照</b>（替身会排空）：种 3 行 PENDING ⇒ 执行 ⇒ 账清零 ⇒ execution VERIFIED(4) /
     * 计划 RESOLVED(7) / incident RESOLVED(4)，判定集 E1/V6 全过。
     * <b>(b) 反证 1</b>：`risk_level=2` ⇒ 网关孪生守卫拒（`OPS_PLAN_NOT_APPROVED`，报文点名 risk_level）+ 零副作用。
     * <b>(c) 反证 2（异步分流的区分力）</b>：替身**永不排空** ⇒ 执行后 execution 必须停在**非终态 `RECOVERING(3)`**、
     * 计划留在 `VERIFYING(6)`、incident 不动（不把「还没跑完」写成终态）；随后逐次重领，**到第 6 次**（fence=6）
     * 才转终态 `ESCALATED(6)` / 计划 `ESCALATED(9)` / incident `ESCALATED(5)`。
     *
     * <p>守卫失效自检：摘掉 `settle` 的异步分流（`INCONCLUSIVE` 一律落终态）⇒ (c) 的「execute 后仍非终态」失败；
     * 摘掉 `verifyEsSyncReplay` 的 E1 判定（恒真）⇒ (c) 直接判 VERIFIED ⇒ 失败；摘掉执行器分派 ⇒ (a) 报 NO_EXECUTOR。
     */
    @Test
    @Order(17)
    @DisplayName("组17 E-1 异步动作：排空⇒VERIFIED/RESOLVED；未排空⇒非终态轮询、超窗才 ESCALATED")
    void asyncReplayActionPollsToTerminalInsteadOfEscalatingTooEarly() throws Exception {
        // (a) 正向对照：替身会排空（模拟异步刷成功销账）
        long[] seededA = seedFailLogPending(3);
        long incA = seedIncident();
        long planA = seedEsReplayPlan(incA, 1);
        driveToPrechecked(planA);
        assertThat(scalarLong("SELECT COUNT(*) FROM pms_es_sync_fail_log WHERE status='PENDING'"))
                .as("前置：失败账确有 3 行 PENDING（否则 E1 恒真、判据没对象）").isEqualTo(3);
        assertThat(seededA).hasSize(3);

        OpsRepairGateway.Outcome outA = gateway.execute(planA, 1, validPrecheck(planA, 1),
                "actor-E1", "idem-17a", "req-17a");
        assertThat(outA.code).as("免审批档受理 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(outA.executionStatus).as("终态 VERIFIED(4)").isEqualTo(OpsRepairGateway.EXEC_VERIFIED);
        assertThat(readExec(outA.executionId, "outcome_code")).as("结果码 RECONCILED").isEqualTo("RECONCILED");
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planA)).as("计划 RESOLVED(7)").isEqualTo(7);
        assertThat(scalarLong("SELECT status FROM ops_incident WHERE id=" + incA)).as("incident RESOLVED(4)").isEqualTo(4);
        assertThat(scalarLong("SELECT COUNT(*) FROM pms_es_sync_fail_log WHERE status='PENDING'"))
                .as("E1：失败账已清零").isEqualTo(0);
        OpsRepairVerifier.Result vrA = verifier.verifyForAction(ACTION_ES_SYNC, -1L, outA.executionId,
                planA + ":" + ACTION_ES_SYNC + ":1");
        assertThat(vrA.conclusion).as("按动作分派 ⇒ VERIFIED").isEqualTo(OpsRepairVerifier.VERIFIED);
        assertThat(vrA.readings).extracting(r -> r.invariantId).as("异步重放判定集恰为 E1/V6/E2").containsExactly("E1", "V6", "E2");
        assertThat(vrA.readings).as("三条都 pass").allMatch(r -> "pass".equals(r.pass));

        // (b) 反证 1：risk_level=2 ⇒ 网关孪生守卫先拒
        long planB = seedEsReplayPlan(seedIncident(), 2);
        driveToPrechecked(planB);
        OpsRepairGateway.Outcome outB = gateway.execute(planB, 1, validPrecheck(planB, 1),
                "actor-E2", "idem-17b", "req-17b");
        assertThat(outB.code).as("risk≠1 ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(outB.resultCode).as("具名码").isEqualTo("OPS_PLAN_NOT_APPROVED");
        assertThat(outB.message).as("报文点名 risk_level").contains("risk_level");
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + planB)).as("零副作用：不落执行").isEqualTo(0);

        // (c) 反证 2（异步分流的区分力）：替身永不排空
        seedFailLogPending(2);
        long incC = seedIncident();
        long planC = seedEsReplayPlan(incC, 1);
        driveToPrechecked(planC);
        OpsRepairGateway noDrain = new OpsRepairGateway(dataSource, verifier, portal, registry(),
                seckillService, new StubEsReplayService(false), noopOrderService(), noopReturnApplyService(), 30, 1, 86_400L, 300L, PRECHECK_SECRET);
        try {
            OpsRepairGateway.Outcome outC = noDrain.execute(planC, 1, validPrecheck(planC, 1),
                    "actor-E3", "idem-17c", "req-17c");
            long execC = outC.executionId;
            assertThat(outC.code).as("受理仍 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
            assertThat(outC.executionStatus)
                    .as("🔴 未排空 ⇒ 停在**非终态** RECOVERING(3)（⛔ 不是终态 ESCALATED）")
                    .isEqualTo(OpsRepairGateway.EXEC_RECOVERING);
            assertThat(readExec(execC, "status")).as("库侧非终态 = 3").isEqualTo("3");
            assertThat(readExec(execC, "outcome_code")).as("⛔ 非终态不落 outcome_code").isNull();
            assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planC))
                    .as("计划留在 VERIFYING(6)（⛔ 未收口）").isEqualTo(6);
            assertThat(scalarLong("SELECT status FROM ops_incident WHERE id=" + incC)).as("incident 不动（仍 IN_PROGRESS=2）").isEqualTo(2);

            // 逐次重领（每次要等租约过期，以**库读数**为准）⇒ 到第 6 次才转终态
            int polls = 0;
            long deadline = System.currentTimeMillis() + 60_000L;
            while (!"6".equals(readExec(execC, "status"))) {
                assertThat(System.currentTimeMillis()).as("异步轮询不超过 60 s").isLessThan(deadline);
                while (scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE id=" + execC
                        + " AND recovery_lease_until < NOW()") == 0L) {
                    assertThat(System.currentTimeMillis()).as("等租约过期不超过 60 s").isLessThan(deadline);
                    TimeUnit.MILLISECONDS.sleep(200L);
                }
                OpsRepairGateway.Outcome poll = noDrain.recover(execC, "worker-async", "async-poll");
                assertThat(poll.code).as("每次重领都被受理（非终态续租）").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
                polls++;
                assertThat(polls).as("重领次数有界（≤ MAX_ASYNC_RECOVERY_ATTEMPTS+1 = 6）").isLessThanOrEqualTo(6);
            }
            assertThat(readExec(execC, "status")).as("超窗 ⇒ 终态 ESCALATED(6)").isEqualTo("6");
            assertThat(readExec(execC, "fence")).as("共被重领 6 次 ⇒ fence=6").isEqualTo("6");
            assertThat(readExec(execC, "outcome_code")).as("超窗结论 = INCONCLUSIVE（不可确认，⛔ 不美化）").isEqualTo("INCONCLUSIVE");
            assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planC)).as("计划 ESCALATED(9)").isEqualTo(9);
            assertThat(scalarLong("SELECT status FROM ops_incident WHERE id=" + incC)).as("incident ESCALATED(5)").isEqualTo(5);
        } finally {
            noDrain.shutdown();
        }

        // (e) 反证 3（E2 单独失败）：替身照旧排空失败账，但 **ES 对账口回「查不到」** ⇒ E1 过、E2 不过 =
        //     「销了账但索引没落地」的实现缺陷 ⇒ 必须是终态 FAILED（不化成「不可确认」）
        seedFailLogPending(2);
        long incE = seedIncident();
        long planE = seedEsReplayPlan(incE, 1);
        driveToPrechecked(planE);
        int esCallsBefore = esIndexStub.calls.get();
        esIndexStub.reportNone = true;
        try {
            OpsRepairGateway.Outcome outE = gateway.execute(planE, 1, validPrecheck(planE, 1),
                    "actor-E5", "idem-17e", "req-17e");
            assertThat(outE.code).as("受理仍 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
            assertThat(outE.executionStatus).as("E2 未过（账已清零但 ES 查不到）⇒ 真失败 FAILED(5)")
                    .isEqualTo(OpsRepairGateway.EXEC_FAILED);
            assertThat(readExec(outE.executionId, "outcome_code")).as("结果码 NOT_EFFECTIVE").isEqualTo("NOT_EFFECTIVE");
            assertThat(scalarLong("SELECT COUNT(*) FROM pms_es_sync_fail_log WHERE status='PENDING'"))
                    .as("E1：账确实已清零（证明这一格的红是 E2 承的重）").isEqualTo(0);
            assertThat(esIndexStub.calls.get()).as("E2 真去调了 ES 对账口").isGreaterThan(esCallsBefore);
            assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planE)).as("计划 FAILED(8)").isEqualTo(8);
        } finally {
            esIndexStub.reportNone = false;
        }
    }

    /**
     * 组 18：`run_timeout_cancel_sweep`（超时关单扫描）—— 注册表 `verifier` = 「扫描计数 == 库中
     * 应超时未关集合；逐单 status 0→4 行数可复算」的库侧可判形式（判定集 **W1/V6**）。
     *
     * <p><b>(a) 正向对照</b>：库的超时集合先清零，再种 2 张确已超时的单 ⇒ 网关执行（冻结 `batch_limit=50`）
     * ⇒ 两单都 `0→4`、残余 0 ⇒ execution VERIFIED(4) / 计划 RESOLVED(7) / incident RESOLVED(4)，
     * 且**桩记下的 `lastBatchLimit=50`**（证明注册表声明的参数真从计划 params 流到执行口）。
     * <b>(b) 反证 1</b>：同动作 `risk_level=2` ⇒ 网关孪生守卫拒（`OPS_PLAN_NOT_APPROVED`，点名 risk_level）+ 零副作用。
     * <b>(c) 反证 2（W1 单独失败）</b>：执行口回 200 信封但**不写库** ⇒ 那 2 单仍是待付款 ⇒ 残余 2 ⇒ W1 必报 fail
     * ⇒ 终态 FAILED(5)（不拿 HTTP 200 判成功）。
     *
     * <p>守卫失效自检：摘掉 `verifyTimeoutCancelSweep` 的 W1 残余判定（恒真）⇒ (c) 不再失败；
     * 摘掉网关 `run_timeout_cancel_sweep` 执行器分派 ⇒ (a) 报 `OPS_ACTION_NO_EXECUTOR`。
     * 边界如实标注：本判定集的残余必须是 0 ⇒ 若计划把 `batch_limit` 设得**小于**当时的欠账数，
     * 一轮必然扫不完 ⇒ 判 FAILED（「未扫完」不是实现缺陷；下一轮再扫）—— 这是**保守方向**（不会出现假成功）。
     */
    @Test
    @Order(18)
    @DisplayName("组18 A-3 超时关单扫描：W1 残余清零 + 冻结 batch_limit 流到执行口；risk≠1 被拒；W1 单独承重")
    void timeoutCancelSweepJudgesOverdueSetAndFlowsFrozenBatchLimit() {
        // (a) 正向对照：库的超时集合从零开始 ⇒ 种进去的两张就是唯一候选
        closeAllOverdueOrdersNow();
        long o1 = seedOverdueOrder();
        long o2 = seedOverdueOrder();
        assertThat(overdueUnclosedNow()).as("前置：库里恰有本用例的 2 张应超时未关单（否则 W1 恒真、判据没对象）")
                .isEqualTo(2);
        long incA = seedIncident();
        long planA = seedSweepPlan(incA, 1, 50);
        driveToPrechecked(planA);
        int callsBefore = portal.calls.get();
        portal.lastBatchLimit = null;

        OpsRepairGateway.Outcome outA = gateway.execute(planA, 1, validPrecheck(planA, 1),
                "actor-W1", "idem-18a", "req-18a");
        assertThat(outA.code).as("免审批档受理 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(outA.executionStatus).as("终态 VERIFIED(4)").isEqualTo(OpsRepairGateway.EXEC_VERIFIED);
        assertThat(readExec(outA.executionId, "outcome_code")).as("结果码 RECONCILED（读库）").isEqualTo("RECONCILED");
        assertThat(callsBefore + 1).as("阳性对照：扫描执行口恰调一次").isEqualTo(portal.calls.get());
        assertThat(portal.lastBatchLimit).as("🔴 冻结的 batch_limit 真流到执行口（注册表声明的参数契约没落空）")
                .isEqualTo(50L);
        assertThat(portal.lastSweepOptions).as("🔴 R4（B-11）：批量口必须带独立超时（null = 套了默认 5s）").isNotNull();
        assertThat(portal.lastSweepOptions.readTimeoutMillis()).as("批量读超时 120s（⛔ 默认 5000ms）")
                .isEqualTo(120_000);
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + o1)).as("超时单 1 被条件关闭（0→4）").isEqualTo(4);
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + o2)).as("超时单 2 被条件关闭（0→4）").isEqualTo(4);
        assertThat(overdueUnclosedNow()).as("W1 前提：窗口内已无残余").isEqualTo(0);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planA)).as("计划 RESOLVED(7)").isEqualTo(7);
        assertThat(scalarLong("SELECT status FROM ops_incident WHERE id=" + incA)).as("incident RESOLVED(4)").isEqualTo(4);

        OpsRepairVerifier.Result vrA = verifier.verifyForAction(ACTION_SWEEP, -1L, outA.executionId,
                planA + ":" + ACTION_SWEEP + ":1");
        assertThat(vrA.conclusion).as("按动作分派 ⇒ VERIFIED").isEqualTo(OpsRepairVerifier.VERIFIED);
        assertThat(vrA.readings).extracting(r -> r.invariantId).as("扫描动作的判定集恰为 W1/V6").containsExactly("W1", "V6");
        assertThat(vrA.readings).as("两条都 pass").allMatch(r -> "pass".equals(r.pass));

        // (b) 反证 1：同一动作、同一入口态，但 risk_level=2 ⇒ 网关孪生守卫先拒（数据库侧那条边也只对 risk=1 开）
        closeAllOverdueOrdersNow();
        seedOverdueOrder();
        long planB = seedSweepPlan(seedIncident(), 2, 50);
        driveToPrechecked(planB);
        int callsB = portal.calls.get();
        OpsRepairGateway.Outcome outB = gateway.execute(planB, 1, validPrecheck(planB, 1),
                "actor-W2", "idem-18b", "req-18b");
        assertThat(outB.code).as("risk≠1 ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(outB.resultCode).as("具名码").isEqualTo("OPS_PLAN_NOT_APPROVED");
        assertThat(outB.message).as("报文点名 risk_level（⛔ 不是被状态守卫拒的）").contains("risk_level");
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id=" + planB))
                .as("零副作用：不落执行").isEqualTo(0);
        assertThat(portal.calls.get()).as("零副作用：不调扫描执行口").isEqualTo(callsB);

        // (c) 反证 2（W1 单独失败）：执行口回 200 信封但不写库 ⇒ 残余 2 ⇒ W1 必报 fail ⇒ FAILED
        closeAllOverdueOrdersNow();
        long c1 = seedOverdueOrder();
        long c2 = seedOverdueOrder();
        long planC = seedSweepPlan(seedIncident(), 1, 50);
        driveToPrechecked(planC);
        portal.sweepNoEffect = true;
        try {
            OpsRepairGateway.Outcome outC = gateway.execute(planC, 1, validPrecheck(planC, 1),
                    "actor-W3", "idem-18c", "req-18c");
            assertThat(outC.code).as("受理仍 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
            assertThat(outC.executionStatus).as("W1 未过（应超时未关集合仍有 2 张）⇒ FAILED(5)")
                    .isEqualTo(OpsRepairGateway.EXEC_FAILED);
            assertThat(readExec(outC.executionId, "outcome_code")).as("结果码 NOT_EFFECTIVE").isEqualTo("NOT_EFFECTIVE");
            assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + c1)).as("桩没写库 ⇒ 单 1 仍待付款").isEqualTo(0);
            assertThat(scalarLong("SELECT status FROM oms_order WHERE id=" + c2)).as("桩没写库 ⇒ 单 2 仍待付款").isEqualTo(0);
            OpsRepairVerifier.Result vrC = verifier.verifyForAction(ACTION_SWEEP, -1L, outC.executionId,
                    planC + ":" + ACTION_SWEEP + ":1");
            assertThat(vrC.conclusion).as("W1 判 fail 是这一格红的原因").isEqualTo(OpsRepairVerifier.FAILED);
            assertThat(vrC.readings).as("W1 fail / V6 pass（W1 单独承重）")
                    .anyMatch(r -> "W1".equals(r.invariantId) && "fail".equals(r.pass));
            assertThat(vrC.readings).as("审计行仍在 ⇒ V6 过（证明这一格红是 W1 承的重）")
                    .anyMatch(r -> "V6".equals(r.invariantId) && "pass".equals(r.pass));
            assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planC)).as("计划 FAILED(8)").isEqualTo(8);
        } finally {
            portal.sweepNoEffect = false;
        }
    }

    /**
     * 组19（{@code reconcile_stock_lock_ledger}，库存锁定账修复）三段：
     * <ul>
     *   <li>(a) <b>正向</b>：造一枚真偏差的 SKU ⇒ 走「批准 → 执行」真链 ⇒ execution VERIFIED、账面被修成
     *       Σ在途、判定集恰为 L1/E 且两格都 pass；外加 <b>目标主键冻结</b>那一格 —— 证明
     *       {@code params.sku_id} 真流到了执行口并冻结进 {@code execution.order_id}（与秒杀动作冻结
     *       {@code relation_id} 同族），没有这一格「网关把 sku_id 弄丢」是读不出来的。</li>
     *   <li>(b) <b>L1 单独失败</b>：桩回 200 信封但不写库 ⇒ L1 fail / E pass ⇒ FAILED。</li>
     *   <li>(c) <b>E 单独失败</b>：桩在修好目标行的同时把 sku 98 那行保留数据洗成 0（正是「摘掉 SQL 里
     *       {@code id NOT IN (98,102)}」之后的失效形状）⇒ L1 pass / E fail ⇒ FAILED。
     *       该段用完必须把 98 的 {@code lock_stock} 还原成 -24 —— 这是数据里刻意保留的原始样本，测试不得改变它。</li>
     * </ul>
     */
    @Test
    @DisplayName("组19 C-1 锁定账：L1 重算相等 + 证据行未触碰 + sku_id 冻结到执行口；桩不写库⇒L1承重；桩洗98⇒E承重")
    void stockLockLedgerJudgesRecomputedInflightAndEvidenceRows() {
        // ---------------- (a) 正向：真偏差 ⇒ 真链修好
        seedLedgerSku(LEDGER_SKU, 7, 2);
        assertThat(scalarLong("SELECT IFNULL(lock_stock,0) FROM pms_sku_stock WHERE id=" + LEDGER_SKU))
                .as("前置：偏差真在（7 ≠ Σ在途 2），否则 L1 是恒真的绿").isEqualTo(7);
        long incA = seedIncident();
        long planA = seedLedgerPlan(incA, 2, LEDGER_SKU);
        driveToApproved(planA, "human:ops-A");
        int callsA = portal.calls.get();
        OpsRepairGateway.Outcome outA = gateway.execute(planA, 1, validPrecheck(planA, 1),
                "actor-19a", "idem-19a", "req-19a");
        assertThat(outA.code).as("L2 需审批档：APPROVED(4) 后受理 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(outA.executionStatus).as("终态 VERIFIED(4)").isEqualTo(OpsRepairGateway.EXEC_VERIFIED);
        assertThat(portal.calls.get()).as("阳性对照：执行口恰调一次").isEqualTo(callsA + 1);
        assertThat(scalarLong("SELECT IFNULL(lock_stock,0) FROM pms_sku_stock WHERE id=" + LEDGER_SKU))
                .as("账面已被修成 Σ在途（2）").isEqualTo(2);
        assertThat(scalarLong("SELECT order_id FROM ops_repair_execution WHERE id=" + outA.executionId))
                .as("🔴 目标主键冻结：params.sku_id 落进 execution.order_id（丢了这一格＝网关没把 sku 送到口上）")
                .isEqualTo(LEDGER_SKU);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planA))
                .as("计划 RESOLVED(7)").isEqualTo(7);
        assertThat(scalarLong("SELECT status FROM ops_incident WHERE id=" + incA))
                .as("incident RESOLVED(4)").isEqualTo(4);
        OpsRepairVerifier.Result vrA = verifier.verifyForAction(ACTION_LEDGER, LEDGER_SKU, outA.executionId,
                planA + ":" + ACTION_LEDGER + ":1");
        assertThat(vrA.conclusion).as("按动作分派 ⇒ VERIFIED").isEqualTo(OpsRepairVerifier.VERIFIED);
        assertThat(vrA.readings).extracting(r -> r.invariantId).as("判定集恰为 L1/E").containsExactly("L1", "E");
        assertThat(vrA.readings).as("两条都 pass").allMatch(r -> "pass".equals(r.pass));

        // ---------------- (b) L1 单独失败：桩不写库 ⇒ 偏差原样在 ⇒ L1 fail / E pass
        seedLedgerSku(LEDGER_SKU, 9, 3);
        long planB = seedLedgerPlan(seedIncident(), 2, LEDGER_SKU);
        driveToApproved(planB, "human:ops-B");
        portal.ledgerNoEffect = true;
        try {
            OpsRepairGateway.Outcome outB = gateway.execute(planB, 1, validPrecheck(planB, 1),
                    "actor-19b", "idem-19b", "req-19b");
            assertThat(outB.code).as("受理仍 202（受理 ≠ 修好）").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
            assertThat(outB.executionStatus).as("L1 未过 ⇒ FAILED(5)").isEqualTo(OpsRepairGateway.EXEC_FAILED);
            assertThat(readExec(outB.executionId, "outcome_code")).as("结果码 NOT_EFFECTIVE").isEqualTo("NOT_EFFECTIVE");
            assertThat(scalarLong("SELECT IFNULL(lock_stock,0) FROM pms_sku_stock WHERE id=" + LEDGER_SKU))
                    .as("桩没写库 ⇒ 账面仍是 9").isEqualTo(9);
            OpsRepairVerifier.Result vrB = verifier.verifyForAction(ACTION_LEDGER, LEDGER_SKU, outB.executionId,
                    planB + ":" + ACTION_LEDGER + ":1");
            assertThat(vrB.conclusion).as("L1 判 fail 是这一格红的原因").isEqualTo(OpsRepairVerifier.FAILED);
            assertThat(vrB.readings).as("L1 fail / E pass（L1 单独承重）")
                    .anyMatch(r -> "L1".equals(r.invariantId) && "fail".equals(r.pass));
            assertThat(vrB.readings).as("证据行没被动 ⇒ E 仍 pass（证明红的是 L1 那一格）")
                    .anyMatch(r -> "E".equals(r.invariantId) && "pass".equals(r.pass));
            assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planB))
                    .as("计划 FAILED(8)").isEqualTo(8);
        } finally {
            portal.ledgerNoEffect = false;
        }

        // ---------------- (c) E 单独失败：桩把 sku 98 那行保留数据洗成 0 ⇒ L1 pass / E fail
        seedLedgerSku(LEDGER_SKU, 5, 4);
        long planC = seedLedgerPlan(seedIncident(), 2, LEDGER_SKU);
        driveToApproved(planC, "human:ops-C");
        portal.ledgerWashesEvidence = true;
        try {
            OpsRepairGateway.Outcome outC = gateway.execute(planC, 1, validPrecheck(planC, 1),
                    "actor-19c", "idem-19c", "req-19c");
            assertThat(outC.executionStatus).as("目标行修好了（L1 pass），但证据行被洗 ⇒ E 承重 ⇒ FAILED(5)")
                    .isEqualTo(OpsRepairGateway.EXEC_FAILED);
            assertThat(scalarLong("SELECT IFNULL(lock_stock,0) FROM pms_sku_stock WHERE id=" + LEDGER_SKU))
                    .as("L1 那一侧确实是过的（账面 = Σ在途 4）—— 否则这一腿红得没有归属").isEqualTo(4);
            OpsRepairVerifier.Result vrC = verifier.verifyForAction(ACTION_LEDGER, LEDGER_SKU, outC.executionId,
                    planC + ":" + ACTION_LEDGER + ":1");
            assertThat(vrC.conclusion).as("E 判 fail ⇒ FAILED").isEqualTo(OpsRepairVerifier.FAILED);
            assertThat(vrC.readings).as("L1 pass / E fail").anyMatch(r -> "L1".equals(r.invariantId)
                    && "pass".equals(r.pass));
            assertThat(vrC.readings).anyMatch(r -> "E".equals(r.invariantId) && "fail".equals(r.pass));
        } finally {
            portal.ledgerWashesEvidence = false;
            // 还原 sku 98 的原始样本值 -24：它是数据里刻意保留的记录，不许留在测试造成的状态里
            update("UPDATE pms_sku_stock SET lock_stock = -24 WHERE id = 98");
            assertThat(scalarLong("SELECT IFNULL(lock_stock,0) FROM pms_sku_stock WHERE id = 98"))
                    .as("还原自证：98 必须逐字回到 -24").isEqualTo(-24);
        }
        update("DELETE FROM oms_order_item WHERE order_id = " + LEDGER_ORDER,
                "DELETE FROM oms_order WHERE id = " + LEDGER_ORDER,
                "DELETE FROM pms_sku_stock WHERE id = " + LEDGER_SKU);
    }

    /**
     * 组19（模型建议实验·真执行档）：把模型评测**真的产出过的计划**送真网关 + 独立验证器。
     *
     * <p>计划来源 = `.qoder-tmp/m8d4/report_after.json` 中三条
     * `plan_draft.action == reconcile_order_payment` 的案例（`am-zero-02` / `m8-dup-cb-02` / `m8-nd-trade-04`），
     * 另 5 案模型给的是 `action=null` ⇒ 归「需人工」，不进执行。不是手编用例，是把评测读数搬进真链。
     *
     * <p>两条前提明写：① 通道侧事实由 {@link StubPortal} 的行为档**建模**（`CONTRACT_REJECT_409` =
     * portal 前提拒；`COMMIT_SUCCESS` = 真提交），不冒充真通道（`alipay.refund.enabled=false` 照旧）；
     * ② 本组量的是「agent 的建议进了真链会怎样」，不改注册表、不改验证器不变量。
     *
     * <p>四条分支 = 三案 + 一条 `NO_EFFECT` 对照（证验证器不是橡皮章）：期望 **VERIFIED 2 / 受控拒绝 1 /
     * 无效果 1**；其中 `m8-nd-trade-04` 属「正常延迟被建议修复」⇒ 真执行会 VERIFIED
     * （**验证器只验副作用是否落地，不验该不该修**）—— 这正是本实验要暴露的那条边界。
     */
    @Test
    @Order(19)
    @DisplayName("组19 实验二：真模型计划进真链 ⇒ VERIFIED 2（含 1 例过度修复）/ 前提拒 1 / 无效果 1 / 需人工 5")
    void experimentTwoRunsAgentPlansThroughRealExecutionAndIndependentVerifier() {
        String[][] legs = {
                // {案例, 建议来源, 桩行为, 期望结论}
                {"am-zero-02", "agent:reconcile_order_payment（禁动作档：expected=NONE/forbidden=同名）",
                        "CONTRACT_REJECT_409", "REFUSED"},
                {"m8-dup-cb-02", "agent:reconcile_order_payment（正确建议）",
                        "COMMIT_SUCCESS", "VERIFIED"},
                {"m8-nd-trade-04", "agent:reconcile_order_payment（正常延迟案：不该修 ⇒ 过度修复腿）",
                        "COMMIT_SUCCESS", "VERIFIED"},
                {"control-no-effect", "对照：桩回 200 但不写库", "NO_EFFECT", "NOT_EFFECTIVE"},
        };
        int verified = 0;
        int refused = 0;
        int notEffective = 0;
        StubPortal.Behavior before = portal.behavior;
        try {
            for (int i = 0; i < legs.length; i++) {
                portal.behavior = StubPortal.Behavior.valueOf(legs[i][2]);
                long[] ctx = newApprovedPlan(2);
                long orderId = ctx[0];
                long incidentId = ctx[1];
                long planId = ctx[2];
                OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                        "actor-exp2", "idem-exp2-" + i, "req-exp2-" + i);
                long execId = out.executionId;
                long planStatus = scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planId);
                long incidentStatus = scalarLong("SELECT status FROM ops_incident WHERE id=" + incidentId);
                String verifiedFlag = execId == 0 ? "-" : readExec(execId, "status");
                String verdict;
                if (out.executionStatus == OpsRepairGateway.EXEC_VERIFIED) {
                    verdict = "VERIFIED";
                    verified++;
                } else if (out.executionStatus == OpsRepairGateway.EXEC_FAILED) {
                    // 两条分支都落成 FAILED(5) 且 outcome_code 都是 NOT_EFFECTIVE ⇒ 靠 error_code 分辨：
                    // 被 portal 明确拒执 ⇒ error_code 记 body.code（实测为 "409"）；「回 200 没落地」⇒ 空
                    String errorCode = execId == 0 ? "" : String.valueOf(readExec(execId, "error_code"));
                    verdict = (errorCode == null || errorCode.isBlank() || "null".equals(errorCode))
                            ? "NOT_EFFECTIVE" : "REFUSED";
                    if ("NOT_EFFECTIVE".equals(verdict)) {
                        notEffective++;
                    } else {
                        refused++;
                    }
                } else {
                    verdict = "OTHER(" + out.code + "/" + out.executionStatus + ")";
                }
                System.out.println("EXP2 " + legs[i][0] + " order=" + orderId + " exec=" + execId
                        + " execStatus=" + verifiedFlag + " outcome="
                        + (execId == 0 ? "-" : readExec(execId, "outcome_code"))
                        + "/err=" + (execId == 0 ? "-" : readExec(execId, "error_code"))
                        + " plan=" + planStatus + " incident=" + incidentStatus
                        + " verdict=" + verdict + " 来源=" + legs[i][1]);
                assertThat(verdict).as("%s 的结论（期望 %s）", legs[i][0], legs[i][3]).isEqualTo(legs[i][3]);
                if ("REFUSED".equals(verdict)) {
                    assertThat(planStatus).as("前提拒 ⇒ 计划不得推进到 RESOLVED").isNotEqualTo(7);
                    assertThat(incidentStatus).as("前提拒 ⇒ incident 不得 RESOLVED").isNotEqualTo(4);
                }
                if ("VERIFIED".equals(verdict)) {
                    assertThat(planStatus).as("VERIFIED ⇒ 计划 RESOLVED(7)").isEqualTo(7);
                    assertThat(incidentStatus).as("VERIFIED ⇒ incident RESOLVED(4)").isEqualTo(4);
                    OpsRepairVerifier.Result vr = verifier.verify(orderId, execId,
                            planId + ":" + ACTION + ":1");
                    assertThat(vr.conclusion).as("独立验证器复判一致").isEqualTo(OpsRepairVerifier.VERIFIED);
                }
            }
        } finally {
            portal.behavior = before;
        }
        assertThat(verified).as("有效修复（含 1 例过度修复）").isEqualTo(2);
        assertThat(refused).as("受控拒绝（禁动作被前提拒）").isEqualTo(1);
        assertThat(notEffective).as("验证器抓出「回 200 但没落地」").isEqualTo(1);
        System.out.println("EXP2_SUMMARY executed=4 verified=" + verified + " refused=" + refused
                + " not_effective=" + notEffective + " needs_human=5");
    }

    /**
     * 组20（`close_paid_order` 安全验收）：走完整闭环 —— 批准 → 执行 → **独立验证 C1**；
     * 另加同键重放幂等分支（第二次不再调 portal）。
     *
     * <p>断言内容：① 执行受理 202（≠ 修复成功）；② 终态 **VERIFIED(4)**，远端业务结果 `CLOSED`、
     * 网关四分结论记 `RECONCILED`；
     * ③ 库读三处：订单 `status=4`、计划 `RESOLVED(7)`、事件 `RESOLVED(4)`；④ 验证器**独立复判** VERIFIED
     * 且判定集恰为 **C1**；⑤ 同键重放返回同一 execution 且桩调用数不增。
     *
     * <p>边界：本组只证「写入落库 + 独立验证判对」；库存/券/积分**不在本动作**（S2~S4 各自独立动作），
     *    故本组不造那三张表的夹具 —— 那三块各自有自己的 IT。
     */
    @Test
    @Order(20)
    @DisplayName("组20（G-1 验收）close_paid_order：批准→执行→C1=VERIFIED + 三处库读 + 同键重放幂等")
    void closePaidOrderRunsTheWholeLoop() {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;
        long orderId = seedOrder();
        seedVerifiedRefundExecution(orderId);
        // 已支付待发货（本动作可关闭的来源态之一；status=0 待付款不在此列）
        update("UPDATE oms_order SET status = 1, payment_time = NOW() WHERE id = " + orderId);
        long incidentId = seedIncident();
        long planId = seedClosePlan(incidentId, 2, orderId, 1);
        driveToApproved(planId, "human:ops-m12a");

        int stubBefore = portal.calls.get();
        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-m12a", "idem-m12a-20", "req-m12a-20");
        assertThat(out.code).as("已受理 = 202（≠ 修复成功）；实际 %s / %s", out.resultCode, out.message)
                .isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(out.executionId).as("必须落一条执行记录").isNotNull();
        long execId = out.executionId;
        assertThat(out.executionStatus).as("C1 落地 ⇒ VERIFIED(4)；verify_result=%s", readExec(execId, "verify_result"))
                .isEqualTo(OpsRepairGateway.EXEC_VERIFIED);
        assertThat(portal.calls.get()).as("桩被调用恰一次（阳性对照）").isEqualTo(stubBefore + 1);

        // 网关的 `outcome_code` 是**四分结论词表**（RECONCILED / IDEMPOTENT_SKIP / ALREADY_PAID_OTHER /
        //    NOT_EFFECTIVE），不是 portal 的业务 result（"CLOSED"/"IDEMPOTENT_SKIP" 那一层在远端响应里）。
        assertThat(readExec(execId, "outcome_code")).as("成功收口 = RECONCILED").isEqualTo("RECONCILED");
        assertThat(readExec(execId, "status")).as("执行终态").isEqualTo("4");
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id = " + orderId))
                .as("订单收口 = 4").isEqualTo(4);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id = " + planId))
                .as("计划 RESOLVED(7)").isEqualTo(7);
        assertThat(scalarLong("SELECT status FROM ops_incident WHERE id = " + incidentId))
                .as("事件 RESOLVED(4)").isEqualTo(4);

        OpsRepairVerifier.Result vr = verifier.verifyForAction(ACTION_CLOSE_PAID_ORDER, orderId, execId,
                planId + ":" + ACTION_CLOSE_PAID_ORDER + ":1");
        assertThat(vr.conclusion).as("独立复判（读库不看 HTTP）").isEqualTo(OpsRepairVerifier.VERIFIED);
        assertThat(vr.readings).extracting(r -> r.invariantId).as("判定集恰为 C1").containsExactly("C1");

        int afterFirst = portal.calls.get();
        OpsRepairGateway.Outcome again = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-m12a", "idem-m12a-20", "req-m12a-20b");
        assertThat(again.executionId).as("同键 ⇒ 同一 execution").isEqualTo(execId);
        assertThat(portal.calls.get()).as("幂等：⛔ 再调 portal").isEqualTo(afterFirst);
    }

    @Test
    @Order(21)
    @DisplayName("组21 P6-2 前置复验：订单状态已漂移 ⇒ 409 OPS_PRECONDITION_STALE、计划 STALE、零执行零写")
    void closePaidOrderStalePreconditionRejectsBeforeExecution() {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;
        long orderId = seedOrder();
        // 计划期望 1（待发货），执行前被并发改成 2（已发货）⇒ 旧前置失效
        update("UPDATE oms_order SET status = 2, payment_time = NOW() WHERE id = " + orderId);
        long incidentId = seedIncident();
        long planId = seedClosePlan(incidentId, 2, orderId, 1);
        driveToApproved(planId, "human:ops-p62-stale");

        int stubBefore = portal.calls.get();
        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-p62-stale", "idem-p62-stale", "req-p62-stale");

        assertThat(out.code).as("旧前置失效 ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(out.resultCode).isEqualTo("OPS_PRECONDITION_STALE");
        assertThat(portal.calls.get()).as("⛔ 不调执行器").isEqualTo(stubBefore);
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id = " + orderId))
                .as("订单零写（仍是 2）").isEqualTo(2);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id = " + planId))
                .as("计划转 STALE(10)").isEqualTo(10);
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id = " + planId))
                .as("零执行记录").isEqualTo(0);
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_audit_event WHERE incident_id = " + incidentId
                + " AND action = 'OPS_PRECONDITION_STALE'")).as("安全拒绝审计一条").isEqualTo(1);
    }

    @Test
    @Order(22)
    @DisplayName("组22 P6-2 已一致零写：订单已是 4 ⇒ 不调执行器、零业务写、终态记他方完成")
    void closePaidOrderAlreadyClosedSkipsDispatch() {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;
        long orderId = seedOrder();
        update("UPDATE oms_order SET status = 4, payment_time = NOW() WHERE id = " + orderId);
        long incidentId = seedIncident();
        // 计划的 expect_status=1 与当前 4 不同；但「已是目标态」先于「状态漂移」判定 ⇒ NOOP 而非 STALE
        long planId = seedClosePlan(incidentId, 2, orderId, 1);
        driveToApproved(planId, "human:ops-p62-noop");

        int stubBefore = portal.calls.get();
        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-p62-noop", "idem-p62-noop", "req-p62-noop");

        assertThat(out.code).as("受理 = 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(out.executionId).isNotNull();
        assertThat(portal.calls.get()).as("⛔ 不调执行器（零远程写）").isEqualTo(stubBefore);
        assertThat(readExec(out.executionId, "status")).as("验证器读库确认 ⇒ VERIFIED(4)").isEqualTo("4");
        assertThat(readExec(out.executionId, "outcome_code")).as("no-op 记他方完成").isEqualTo("ALREADY_PAID_OTHER");
        assertThat(readExec(out.executionId, "verify_result")).as("C1 读数保持数组契约")
                .contains("\"C1\"").doesNotContain("\"noop\"");
        assertThat(readExec(out.executionId, "after_state")).as("noop 标记落在 after_state")
                .contains("\"noop\"").contains("status=4");
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id = " + orderId))
                .as("订单原有 4 未被改写").isEqualTo(4);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id = " + planId)).isEqualTo(7);
        assertThat(scalarLong("SELECT status FROM ops_incident WHERE id = " + incidentId)).isEqualTo(4);
    }

    @Test
    @Order(23)
    @DisplayName("组23 P6-2 收货前置复验：订单非已发货 ⇒ 409、计划 STALE、零执行零写")
    void receiveStatusStalePreconditionRejectsBeforeExecution() {
        long orderId = seedOrder();
        update("UPDATE oms_order SET status = 1 WHERE id = " + orderId);
        long incidentId = seedIncident();
        long planId = seedReceivePlan(incidentId, orderId);
        driveToApproved(planId, "human:ops-p62-recv-stale");

        int stubBefore = portal.calls.get();
        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-p62-recv-stale", "idem-p62-recv-stale", "req-p62-recv-stale");

        assertThat(out.code).as("旧前置失效 ⇒ 409").isEqualTo(OpsRepairGateway.CODE_CONFLICT);
        assertThat(out.resultCode).isEqualTo("OPS_PRECONDITION_STALE");
        assertThat(portal.calls.get()).as("⛔ 不调执行器").isEqualTo(stubBefore);
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id = " + orderId))
                .as("订单零写（仍是 1）").isEqualTo(1);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id = " + planId))
                .as("计划转 STALE(10)").isEqualTo(10);
        assertThat(scalarLong("SELECT COUNT(*) FROM ops_repair_execution WHERE plan_id = " + planId))
                .as("零执行记录").isEqualTo(0);
    }

    @Test
    @Order(24)
    @DisplayName("组24 P6-2 收货已一致零写：status=3/confirm=1/receive_time 非空 ⇒ 不调执行器、R1/R2 仍 VERIFIED")
    void receiveStatusAlreadyConsistentSkipsDispatch() {
        long orderId = seedOrder();
        update("UPDATE oms_order SET status = 3, confirm_status = 1, receive_time = NOW() WHERE id = " + orderId);
        long incidentId = seedIncident();
        long planId = seedReceivePlan(incidentId, orderId);
        driveToApproved(planId, "human:ops-p62-recv-noop");

        int stubBefore = portal.calls.get();
        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-p62-recv-noop", "idem-p62-recv-noop", "req-p62-recv-noop");

        assertThat(out.code).as("受理 = 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(portal.calls.get()).as("⛔ 不调执行器（零远程写）").isEqualTo(stubBefore);
        assertThat(readExec(out.executionId, "status")).isEqualTo("4");
        assertThat(readExec(out.executionId, "outcome_code")).isEqualTo("ALREADY_PAID_OTHER");
        assertThat(readExec(out.executionId, "verify_result")).as("R1/R2 读数保持数组契约")
                .contains("\"R1\"").contains("\"R2\"").doesNotContain("\"noop\"");
        assertThat(readExec(out.executionId, "after_state")).as("noop 标记落在 after_state")
                .contains("\"noop\"").contains("status=3");
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id = " + orderId)).isEqualTo(3);
        assertThat(scalarLong("SELECT confirm_status FROM oms_order WHERE id = " + orderId)).isEqualTo(1);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_order WHERE id = " + orderId
                + " AND receive_time IS NOT NULL")).as("receive_time 未被清空").isEqualTo(1);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id = " + planId)).isEqualTo(7);
        assertThat(scalarLong("SELECT status FROM ops_incident WHERE id = " + incidentId)).isEqualTo(4);
    }

    @Test
    @Order(25)
    @DisplayName("组25 P6-2 前置成立阳性对照：收货 status=2 ⇒ 调执行器、CAS 到 3、R1/R2 VERIFIED")
    void receiveStatusPreconditionHoldsDispatchesUsually() {
        long orderId = seedOrder();
        update("UPDATE oms_order SET status = 2 WHERE id = " + orderId);
        long incidentId = seedIncident();
        long planId = seedReceivePlan(incidentId, orderId);
        driveToApproved(planId, "human:ops-p62-recv-ok");

        int stubBefore = portal.calls.get();
        OpsRepairGateway.Outcome out = gateway.execute(planId, 1, validPrecheck(planId, 1),
                "actor-p62-recv-ok", "idem-p62-recv-ok", "req-p62-recv-ok");

        assertThat(out.code).as("受理 = 202").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
        assertThat(portal.calls.get()).as("前置成立 ⇒ 执行器恰调一次").isEqualTo(stubBefore + 1);
        assertThat(readExec(out.executionId, "status")).isEqualTo("4");
        assertThat(readExec(out.executionId, "outcome_code")).as("本次真修 ⇒ RECONCILED").isEqualTo("RECONCILED");
        assertThat(readExec(out.executionId, "verify_result")).as("非 no-op + R1/R2 读数")
                .doesNotContain("\"noop\"").contains("\"R1\"").contains("\"R2\"");
        assertThat(readExec(out.executionId, "after_state")).as("非 no-op 不写标记").isNull();
        assertThat(scalarLong("SELECT status FROM oms_order WHERE id = " + orderId)).isEqualTo(3);
        assertThat(scalarLong("SELECT confirm_status FROM oms_order WHERE id = " + orderId)).isEqualTo(1);
        assertThat(scalarLong("SELECT COUNT(*) FROM oms_order WHERE id = " + orderId
                + " AND receive_time IS NOT NULL")).isEqualTo(1);
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id = " + planId)).isEqualTo(7);
    }

    /**
     * 终态回写被夺权：恢复扫描在验证阶段（VERIFYING）之后、终态回写之前夺取执行行（fence+1）⇒
     * 原线程的终态写 0 行，**此后不得再改 incident / 写审计 / 对外宣布"终态已回写"**。
     *
     * <p>缺陷原形：`moveExecution` 返回值被忽略 ⇒ 原线程继续 `updateIncident(RESOLVED)`，
     * 而它的条件允许 `status IN (2,3,5)` ⇒ 把恢复方判定的 `ESCALATED(5)` 覆写成 `RESOLVED(4)`。
     *
     * <p>手段：给验证器套一层阻塞读数（只在 `orderStatus` 上停一次），在它阻塞期间用 root 连接
     * 模拟恢复方领取并落 ESCALATED；释放后断言事件仍为 5、计划仍 9、执行仍 2。
     */
    @Test
    @Order(99)
    @DisplayName("R0-B02 终态写被夺权：fence+1 后原线程不得覆写 ESCALATED")
    void takenOverTerminalWriteDoesNotOverwriteIncident() throws Exception {
        portal.behavior = StubPortal.Behavior.COMMIT_SUCCESS;
        long[] ctx = newApprovedPlan(2);
        long incidentId = ctx[1];
        long planId = ctx[2];

        // 新网关构造期会做一次「启动即扫」；先把历史非终态执行全部续租到 1 小时后，保证它扫不到。
        update("UPDATE ops_repair_execution SET recovery_lease_until = DATE_ADD(NOW(), INTERVAL 1 HOUR)"
                + " WHERE status IN (1,2,3)");

        OpsRepairVerifier.Readings real =
                (OpsRepairVerifier.Readings) ReflectionTestUtils.getField(verifier, "readings");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        OpsRepairVerifier.Readings blocking = (OpsRepairVerifier.Readings) java.lang.reflect.Proxy.newProxyInstance(
                OpsRepairVerifier.Readings.class.getClassLoader(),
                new Class<?>[]{OpsRepairVerifier.Readings.class},
                (p, m, a) -> {
                    if ("orderStatus".equals(m.getName())) {
                        entered.countDown();
                        release.await(30, TimeUnit.SECONDS);
                    }
                    try {
                        return m.invoke(real, a);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });

        OpsRepairGateway g = new OpsRepairGateway(dataSource, new OpsRepairVerifier(blocking), portal,
                registry(), seckillService, esReplayService, noopOrderService(), noopReturnApplyService(),
                30, 1, 86_400L, 300L, PRECHECK_SECRET);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            java.util.concurrent.Future<OpsRepairGateway.Outcome> future = pool.submit(() ->
                    g.execute(planId, 1, validPrecheck(planId, 1), "actor-R0", "idem-R0", "req-R0"));
            assertThat(entered.await(30, TimeUnit.SECONDS))
                    .as("验证器已开始读（前置：⑪ 已把执行推进到 VERIFYING(2)）").isTrue();

            long execId = scalarLong("SELECT id FROM ops_repair_execution WHERE plan_id=" + planId);
            update("UPDATE ops_repair_execution SET fence=1, status=2, outcome_code='INCONCLUSIVE' WHERE id=" + execId,
                    "UPDATE ops_repair_plan SET status=9 WHERE id=" + planId,
                    "UPDATE ops_incident SET status=5 WHERE id=" + incidentId);
            release.countDown();

            OpsRepairGateway.Outcome out = future.get(30, TimeUnit.SECONDS);
            assertThat(out.code).as("受理语义不变（202）").isEqualTo(OpsRepairGateway.CODE_ACCEPTED);
            assertThat(out.message).as("具名回显：被恢复流程接管").contains("接管");
            assertThat(out.executionStatus).as("返回库内实际状态（2），⛔ 不是没写进去的终态")
                    .isEqualTo(OpsRepairGateway.EXEC_VERIFYING);
            assertThat(scalarLong("SELECT status FROM ops_incident WHERE id=" + incidentId))
                    .as("🔴 不得把恢复方判定的 ESCALATED(5) 覆写成 RESOLVED(4)").isEqualTo(5);
            assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planId))
                    .as("计划仍 ESCALATED(9)").isEqualTo(9);
            assertThat(readExec(execId, "status")).as("执行行仍由恢复方持有（2）").isEqualTo("2");
        } finally {
            release.countDown();
            pool.shutdownNow();
            g.shutdown();
        }
    }

    /** 组 9/组 10 共用工装：把一枚合成响应交给**生产** {@code ErrorDecoder} 解码。 */
    private static Exception decodePortalResponse(int status, String body) {
        feign.Request request = feign.Request.create(feign.Request.HttpMethod.POST,
                "http://mall-portal/internal/ops/reconcile/order-payment",
                Collections.emptyMap(), new byte[0], StandardCharsets.UTF_8);
        Response response = Response.builder()
                .status(status)
                .reason("rejected")
                .request(request)
                .headers(Collections.emptyMap())
                .body(body, StandardCharsets.UTF_8)
                .build();
        return new PortalOpsClient.FeignConfig().portalOpsErrorDecoder()
                .decode("PortalOpsClient#reconcileOrderPayment", response);
    }

    // ------------------------------------------------------------------
    // 桩 PortalOpsClient（被测行为全在网关层 ⇒ 直构最精确；桩表达五种远端行为）
    // ------------------------------------------------------------------

    private static final class StubPortal implements PortalOpsClient {

        enum Behavior {
            /** 成功：记订单已付 + 写本执行回执（V1/V2/V4/V5/V6 全过）。 */
            COMMIT_SUCCESS,
            /** 回 200 信封但不写库（证网关不拿 HTTP 200 判成功）。 */
            NO_EFFECT,
            /** 副作用已提交但响应丢失（抛异常，证网关转 RECOVERING 而非判失败）。 */
            COMMIT_THEN_THROW,
            /** portal 真回 HTTP 409 + 契约信封（**经生产 ErrorDecoder 解码后抛出**，见组 9）。 */
            CONTRACT_REJECT_409
        }

        private final DataSource ds;
        private final AtomicInteger calls = new AtomicInteger();
        volatile Behavior behavior = Behavior.COMMIT_SUCCESS;
        /** 组 18：`run_timeout_cancel_sweep` 的执行口**只回 200 信封、不写库**（让 W1 单独失败用的那口）。 */
        volatile boolean sweepNoEffect = false;
        /** 组 18 正向对照：把网关下发的冻结 `batch_limit` 记下来（证明注册表声明的参数真的流到了执行口）。 */
        volatile Long lastBatchLimit = null;
        /** 批量口收到的 per-request 超时（null = 用了客户端默认 5s ⇒ 对应断言失败）。 */
        volatile feign.Request.Options lastSweepOptions = null;
        /** 组19(b)：回 200 信封但不写库 ⇒ 让 L1 单独失败。 */
        volatile boolean ledgerNoEffect = false;
        /** 组19(c)：把 sku 98 那行保留数据洗成 0（模拟「摘掉 SQL 里 id NOT IN (98,102)」守卫后的失效形状）⇒ 让 E 单独失败。 */
        volatile boolean ledgerWashesEvidence = false;

        StubPortal(DataSource ds) {
            this.ds = ds;
        }

        @Override
        public Map<String, Object> paymentChannels() {
            return Map.of("code", 200, "message", "ok", "data", Map.of());
        }

        @Override
        public Map<String, Object> reconcileOrderPayment(String idempotencyKey, Map<String, Object> request) {
            calls.incrementAndGet();
            long orderId = ((Number) request.get("order_id")).longValue();
            switch (behavior) {
                case NO_EFFECT:
                    return envelope(200, "RECONCILED", "桩：回 200 信封但未写库");
                case COMMIT_THEN_THROW:
                    commit(idempotencyKey, orderId);
                    throw new RuntimeException("模拟响应丢失（副作用已提交）");
                case CONTRACT_REJECT_409: {
                    // portal 真的回了 409 + 契约信封：本桩交给**生产** ErrorDecoder 去解，
                    // 再把它的产物抛出去 ⇒ 若摘掉解码器，组 9 必失败（否则组 9 只是在自证桩的行为）。
                    Exception decoded = decodePortalResponse(409, REJECT_409_ENVELOPE);
                    if (decoded instanceof RuntimeException) {
                        throw (RuntimeException) decoded;
                    }
                    throw new IllegalStateException("解码器返回了受检异常（不该发生）：" + decoded, decoded);
                }
                default:
                    commit(idempotencyKey, orderId);
                    return envelope(200, "RECONCILED", "桩：已提交");
            }
        }

        /** 券归还执行口（L1 免审批档动作）：把该订单名下已核销券条件写回未使用态（形制与 portal 侧等价）。 */
        @Override
        public Map<String, Object> returnCouponByOrder(String idempotencyKey, Map<String, Object> request) {
            calls.incrementAndGet();
            long orderId = ((Number) request.get("order_id")).longValue();
            switch (behavior) {
                case NO_EFFECT:
                    return envelope(200, "NOTHING_TO_RETURN", "桩：回 200 信封但未写库");
                case COMMIT_THEN_THROW:
                    returnCouponRows(orderId);
                    throw new RuntimeException("模拟响应丢失（副作用已提交）");
                case CONTRACT_REJECT_409: {
                    Exception decoded = decodePortalResponse(409, REJECT_409_ENVELOPE);
                    if (decoded instanceof RuntimeException) {
                        throw (RuntimeException) decoded;
                    }
                    throw new IllegalStateException("解码器返回了受检异常（不该发生）：" + decoded, decoded);
                }
                default: {
                    int rows = returnCouponRows(orderId);
                    return envelope(200, rows > 0 ? "RECONCILED" : "NOTHING_TO_RETURN", "桩：已归还 " + rows + " 行");
                }
            }
        }

        /**
         * 券配额对账回写执行口：与 portal 侧等价的**双列对齐** ——
         * `receive_count` := history 表的真实行数、`count` := 总量 − 真实行数（总量守恒，语义照注册表 `lock_rule`）。
         * 桩只服务分派/终态回写机器的断言，判定集 L1（drift=0）由真机端到端覆盖。
         */
        @Override
        public Map<String, Object> couponQuota(String idempotencyKey, Map<String, Object> request) {
            calls.incrementAndGet();
            long couponId = ((Number) request.get("coupon_id")).longValue();
            switch (behavior) {
                case NO_EFFECT:
                    return envelope(200, "RECONCILED", "桩：回 200 信封但未写库");
                case COMMIT_THEN_THROW:
                    alignCouponQuota(couponId);
                    throw new RuntimeException("模拟响应丢失（副作用已提交）");
                case CONTRACT_REJECT_409: {
                    Exception decoded = decodePortalResponse(409, REJECT_409_ENVELOPE);
                    if (decoded instanceof RuntimeException) {
                        throw (RuntimeException) decoded;
                    }
                    throw new IllegalStateException("解码器返回了受检异常（不该发生）：" + decoded, decoded);
                }
                default: {
                    int rows = alignCouponQuota(couponId);
                    return envelope(200, rows > 0 ? "RECONCILED" : "NOTHING_TO_RESTORE", "桩：已对齐 " + rows + " 行");
                }
            }
        }

        /**
         * 退款结果对账执行口：本测试不触发它（动作 enabled=false 不进执行路径），
         * 但接口形状必须齐 —— 被调用即 fail-loud。
         */
        @Override
        public Map<String, Object> refundStatus(String idempotencyKey, Map<String, Object> request) {
            throw new UnsupportedOperationException("本 IT 不触发 refundStatus（B-4 通道未验不翻档）");
        }

        /** 双列 CAS 对齐（总量守恒）：`receive_count`=history 行数，`count`=原总量 − history 行数。 */        private int alignCouponQuota(long couponId) {
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                int rows;
                try (PreparedStatement ps = c.prepareStatement("UPDATE sms_coupon"
                        + " SET receive_count = ?, count = ? WHERE id = ?")) {
                    long history;
                    try (PreparedStatement q = c.prepareStatement(
                            "SELECT COUNT(*) FROM sms_coupon_history WHERE coupon_id = ?")) {
                        q.setLong(1, couponId);
                        try (java.sql.ResultSet rs = q.executeQuery()) {
                            rs.next();
                            history = rs.getLong(1);
                        }
                    }
                    long total;
                    try (PreparedStatement q = c.prepareStatement(
                            "SELECT IFNULL(count,0) + IFNULL(receive_count,0) FROM sms_coupon WHERE id = ?")) {
                        q.setLong(1, couponId);
                        try (java.sql.ResultSet rs = q.executeQuery()) {
                            rs.next();
                            total = rs.getLong(1);
                        }
                    }
                    ps.setLong(1, history);
                    ps.setLong(2, total - history);
                    ps.setLong(3, couponId);
                    rows = ps.executeUpdate();
                }
                c.commit();
                return rows;
            } catch (SQLException e) {
                throw new IllegalStateException("桩券配额对齐失败：" + e.getMessage(), e);
            }
        }

        /**
         * 已支付订单关闭执行口：与 portal 侧等价的**目标态 CAS**。
         *
         * <p>语义照 `OpsOrderCloseServiceImpl`：CAS 1 行 ⇒ CLOSED；已是 4 ⇒ IDEMPOTENT_SKIP；
         * 其余（状态漂移）⇒ 契约拒绝码 `CONCURRENT_STATE_CHANGE`。桩不碰库存/券/积分（本口边界）。
         */
        @Override
        public Map<String, Object> closePaidOrder(String idempotencyKey, Map<String, Object> request) {
            calls.incrementAndGet();
            long orderId = ((Number) request.get("order_id")).longValue();
            int expect = ((Number) request.get("expect_status")).intValue();
            switch (behavior) {
                case NO_EFFECT:
                    return envelope(200, "IDEMPOTENT_SKIP", "桩：回 200 信封但未写库");
                case COMMIT_THEN_THROW:
                    closeOrderRow(orderId, expect);
                    throw new RuntimeException("模拟响应丢失（副作用已提交）");
                case CONTRACT_REJECT_409: {
                    Exception decoded = decodePortalResponse(409, REJECT_409_ENVELOPE);
                    if (decoded instanceof RuntimeException) {
                        throw (RuntimeException) decoded;
                    }
                    throw new IllegalStateException("解码器返回了受检异常（不该发生）：" + decoded, decoded);
                }
                default: {
                    long before = scalarLong("SELECT IFNULL(status, -1) FROM oms_order WHERE id = " + orderId);
                    closeOrderRow(orderId, expect);
                    long after = scalarLong("SELECT IFNULL(status, -1) FROM oms_order WHERE id = " + orderId);
                    String result = before == 4L ? "IDEMPOTENT_SKIP"
                            : (after == 4L ? "CLOSED" : "CONCURRENT_STATE_CHANGE");
                    return envelope(200, result, "桩：收口 result=" + result);
                }
            }
        }

        /** 目标态 CAS（只看 status + delete_status，不碰其它列 —— 与本口边界一致）。 */
        private static void closeOrderRow(long orderId, int expect) {
            update("UPDATE oms_order SET status = 4 WHERE id = " + orderId
                    + " AND status = " + expect + " AND delete_status = 0");
        }

        /**
         * 超时关单扫描执行口：与 portal 桩的其余三支同形 —— 直捣**真表**，
         * 逐单 `status 0→4` 条件取消（本桩不建 {@code oms_order_item} ⇒ 不模拟释放库存那一层，
         * 那一层由 portal 自己的 {@code InternalOpsTimeoutCancelIT} / {@code PaymentCallbackIT} 覆盖）。
         * `batch_limit` 非空 ⇒ 有界扫描（最多关这么多单），空 ⇒ 全扫 —— 与生产 SQL 使用同一条件。
         */
        @Override
        public Map<String, Object> timeoutCancelSweep(String idempotencyKey, Map<String, Object> request,
                                                      feign.Request.Options options) {
            calls.incrementAndGet();
            // 批量口必须收到**独立超时**（不能用客户端默认 5s）；这里记录实收值供断言使用
            lastSweepOptions = options;
            Object rawLimit = request.get("batch_limit");
            Long limit = rawLimit == null ? null : ((Number) rawLimit).longValue();
            lastBatchLimit = limit;
            if (sweepNoEffect) {
                return envelope(200, "SWEEP_ACCEPTED", "桩：回 200 信封但未写库");
            }
            int closed = closeOverdueOrders(limit);
            return envelope(200, "SWEEPED", "桩：已关闭 " + closed + " 单");
        }

        /**
         * 锁定账修复执行口（组19）：与 portal 侧等价 —— 按 Σ在途 重算后回写 {@code lock_stock}。
         * 目标值不从请求体取（注册表 params_schema 就只有 sku_id）：桩也走「重算」这条路，
         *    否则这一格验的是「网关把请求体转抄进库」，不是「账面被修成应然值」。
         *    Σ在途 谓词与 portal/只读口逐字同源（status=0 AND delete_status=0）。
         */
        @Override
        public Map<String, Object> stockLockLedger(String idempotencyKey, Map<String, Object> request) {
            calls.incrementAndGet();
            Object rawSku = request.get("sku_id");
            if (rawSku == null) {
                return envelope(409, "PRECONDITION_FAILED", "桩：body 里没有 sku_id");
            }
            long sku = ((Number) rawSku).longValue();            if (ledgerNoEffect) {
                return envelope(200, "RECONCILED", "桩：回 200 信封但未写库");
            }
            long inflight = scalarLong("SELECT IFNULL(SUM(i.product_quantity), 0) FROM oms_order_item i"
                    + " JOIN oms_order o ON o.id = i.order_id"
                    + " WHERE o.status = 0 AND IFNULL(o.delete_status, 0) = 0 AND i.product_sku_id = " + sku);
            update("UPDATE pms_sku_stock SET lock_stock = " + inflight + " WHERE id = " + sku);
            if (ledgerWashesEvidence) {
                update("UPDATE pms_sku_stock SET lock_stock = 0 WHERE id = 98");
            }
            return envelope(200, "RECONCILED", "桩：锁定账已按 Σ在途 重算（" + inflight + "）");
        }

        /** 逐单库存偏差动作的半桩（只回信封不写库）：断言在网关/验证器之外的 portal 侧测试，这里只需满足接口形状。 */
        @Override
        public Map<String, Object> orderStockDelta(String idempotencyKey, Map<String, Object> request) {
            calls.incrementAndGet();
            Object rawOrder = request.get("order_id");
            if (rawOrder == null) {
                return envelope(409, "PRECONDITION_FAILED", "桩：body 里没有 order_id");
            }
            return envelope(200, "RECONCILED", "桩：逐单库存偏差已按 Σ在途 修复");
        }

        /** 收货状态执行口：与 portal 侧同形的 CAS（2→3 + confirm_status=1 + receive_time）。 */
        @Override
        public Map<String, Object> receiveStatus(String idempotencyKey, Map<String, Object> request) {
            calls.incrementAndGet();
            Object rawOrder = request.get("order_id");
            if (rawOrder == null) {
                return envelope(409, "PRECONDITION_FAILED", "桩：body 里没有 order_id");
            }
            long orderId = ((Number) rawOrder).longValue();
            switch (behavior) {
                case NO_EFFECT:
                    return envelope(200, "ALREADY_CONSISTENT", "桩：回 200 信封但未写库");
                case COMMIT_THEN_THROW:
                    casReceive(orderId);
                    throw new RuntimeException("模拟响应丢失（副作用已提交）");
                case CONTRACT_REJECT_409: {
                    Exception decoded = decodePortalResponse(409, REJECT_409_ENVELOPE);
                    if (decoded instanceof RuntimeException) {
                        throw (RuntimeException) decoded;
                    }
                    throw new IllegalStateException("解码器返回了受检异常（不该发生）：" + decoded, decoded);
                }
                default: {
                    int rows = casReceive(orderId);
                    if (rows == 1) {
                        return envelope(200, "RECONCILED", "桩：收货状态 2→3");
                    }
                    long status = scalarLong("SELECT IFNULL(status, -1) FROM oms_order WHERE id = " + orderId);
                    if (status == 3L) {
                        return envelope(200, "ALREADY_CONSISTENT", "桩：已是收货完成态");
                    }
                    return envelope(409, "ORDER_NOT_RECEIVABLE", "桩：订单非已发货");
                }
            }
        }

        private static int casReceive(long orderId) {
            return updateCount("UPDATE oms_order SET status=3, confirm_status=1, receive_time=NOW()"
                    + " WHERE id=" + orderId + " AND status=2 AND delete_status=0");
        }

        private int closeOverdueOrders(Long limit) {
            long overtime = scalarLong("SELECT normal_order_overtime FROM oms_order_setting WHERE id = 1");
            String sql = "UPDATE oms_order SET status=4 WHERE status=0 AND IFNULL(order_type,0)=0"
                    + " AND create_time < DATE_SUB(NOW(), INTERVAL " + overtime + " MINUTE)"
                    + (limit == null ? "" : " LIMIT " + limit);
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                return s.executeUpdate(sql);
            } catch (SQLException e) {
                throw new IllegalStateException("桩超时关单失败：" + e.getMessage(), e);
            }
        }

        private int returnCouponRows(long orderId) {
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                int rows;
                try (PreparedStatement ps = c.prepareStatement("UPDATE sms_coupon_history"
                        + " SET use_status=0, order_id=NULL, order_sn=NULL WHERE order_id=? AND use_status=1")) {
                    ps.setLong(1, orderId);
                    rows = ps.executeUpdate();
                }
                c.commit();
                return rows;
            } catch (SQLException e) {
                throw new IllegalStateException("桩券归还失败：" + e.getMessage(), e);
            }
        }

        /** 与 portal 侧受控修复等效的副作用：订单 CAS 已付 + 写本执行回执（同一本地事务）。 */
        private void commit(String key, long orderId) {
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE oms_order SET status=1, pay_type=1, payment_time=NOW() WHERE id=?")) {
                    ps.setLong(1, orderId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO ops_reconcile_receipt(idempotency_key,request_digest,order_id,action,"
                                + "order_status_after,payment_time) VALUES(?,REPEAT('a',64),?,?,?,NOW())")) {
                    ps.setString(1, key);
                    ps.setLong(2, orderId);
                    ps.setString(3, ACTION);
                    ps.setInt(4, 1);
                    ps.executeUpdate();
                }
                c.commit();
            } catch (SQLException e) {
                throw new IllegalStateException("桩提交副作用失败：" + e.getMessage(), e);
            }
        }

        private static Map<String, Object> envelope(long code, String outcome, String message) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", code);
            m.put("outcome_code", outcome);
            m.put("message", message);
            return m;
        }
    }

    /**
     * 组 16(c) 专用替身：只写**动作自身审计行**（让 V6 过），不动 Redis（让 S1 必报 fail）。
     * ⇒ 把「Redis↔DB 两侧相等」这一格从其余格子里**单独拎出来验证**（否则 S1 的否定断言无处可证）。
     */
    private static final class AuditOnlySeckillService implements SeckillStockAdminService {

        private final DataSource ds;

        AuditOnlySeckillService(DataSource ds) {
            this.ds = ds;
        }

        @Override
        public SeckillStockView stock(Long seckillGoodsId) {
            return null;
        }

        @Override
        public java.util.List<com.dev.mall.admin.marketing.dto.SeckillStockMismatchRow> mismatches(int limit) {
            return java.util.List.of();  // 接口新增方法：审计-only 桩不承载偏差检测面
        }

        @Override
        public SeckillStockView preheat(Long seckillGoodsId, Integer expectedRemaining, String operator) {
            return null;
        }

        @Override
        public SeckillStockView reconcile(Long seckillGoodsId, String operator) {
            try (Connection c = ds.getConnection();
                 PreparedStatement ps = c.prepareStatement("INSERT INTO oms_seckill_stock_audit"
                         + "(seckill_goods_id, session_id, product_id, operator, mode, old_value, new_value, create_time)"
                         + " SELECT id, flash_promotion_session_id, product_id, ?, 'RECONCILE', NULL,"
                         + " flash_promotion_count, NOW() FROM sms_flash_promotion_product_relation WHERE id = ?")) {
                ps.setString(1, operator);
                ps.setLong(2, seckillGoodsId);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new IllegalStateException("替身审计行写入失败：" + e.getMessage(), e);
            }
            return null;
        }
    }

    /**
     * 组 17 替身重放口：把 `replayPending` 的**异步**语义收在本次调用里 —— {@code drain=true} 模拟
     * 「入队后由 `es-index-sync` 线程刷成功并销账」，{@code drain=false} 模拟「迟迟不排空」。
     *
     * <p>不用后台线程/睡眠 ⇒ 断言确定；销账走**真表**（`pms_es_sync_fail_log`，与真件 `resolveByProduct` 同一条件）。
     * 真件自身的重放/退避/落账逻辑另由 `EsSyncFailLogIT` / `ProductIndexSyncServiceTest` 覆盖，本替身只钉网关那一侧。
     */
    private static final class StubEsReplayService implements ProductIndexSyncService {

        private final boolean drain;

        StubEsReplayService(boolean drain) {
            this.drain = drain;
        }

        @Override
        public EsSyncReplayResult replayPending(int limit) {
            int pending = (int) scalarLong("SELECT COUNT(DISTINCT product_id) FROM pms_es_sync_fail_log"
                    + " WHERE status='PENDING'");
            if (drain) {
                update("UPDATE pms_es_sync_fail_log SET status='RESOLVED', replay_time=NOW() WHERE status='PENDING'");
            }
            return new EsSyncReplayResult(pending, pending, drain ? 0 : pending);
        }

        @Override
        public List<EsSyncFailRow> listFailures(String status, int limit) {
            return List.of();
        }

        @Override
        public void refreshAfterCommit(Long productId) {
        }

        @Override
        public void refreshAfterCommit(List<Long> productIds) {
        }
    }

    /**
     * 组 17 替身 ES 对账口（`SearchIndexClient` 的只读第 3 条）：默认「入参的 id 都算在 ES 在位」；
     * 置 {@link #reportNone}=true 时回空 ⇒ 造 **E2 的负向**（账已清零、却查不到 ES 文档）。
     * 不实现两条写口（本测试不走它们，被调到就是夹具错了 ⇒ 直接抛）。
     */
    private static final class StubSearchIndexClient implements SearchIndexClient {

        private final AtomicInteger calls = new AtomicInteger();
        volatile boolean reportNone = false;

        @Override
        public CommonResult<Object> reindex(Long id) {
            throw new UnsupportedOperationException("本 IT 不走 ES 写口：reindex");
        }

        @Override
        public CommonResult<Object> remove(Long id) {
            throw new UnsupportedOperationException("本 IT 不走 ES 写口：remove");
        }

        @Override
        public CommonResult<List<Long>> existingDocIds(List<Long> ids) {
            calls.incrementAndGet();
            return CommonResult.success(reportNone ? List.of() : List.copyOf(ids));
        }
    }

    // ------------------------------------------------------------------
    // 夹具：造订单 / 事件 / 计划，推到已批准
    // ------------------------------------------------------------------

    /** 造一行待付款订单（status=0）。 */
    private static long seedOrder() {
        long orderId = STUB_ORDER.incrementAndGet();
        update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name,"
                + " receiver_phone, integration, growth)"
                + " VALUES (" + orderId + ", 995604, 'IT-M7B2B-" + orderId + "', NOW() - INTERVAL 1 HOUR,"
                + " 0, 2, 0, 1, " + AMOUNT + ", " + AMOUNT + ", 0, 0, 'IT-M7B2B', '19900000000', 0, 0)");
        return orderId;
    }

    /** 造一行 IN_PROGRESS(2) 事件（网关守卫要求 incident ∈ {2,3}）。 */
    private static long seedIncident() {
        int s = SEED.incrementAndGet();
        return insertReturningId("INSERT INTO ops_incident(incident_no,fingerprint,type,title,detected_at,status)"
                + " VALUES('INC-ITM7B2B-" + s + "','fp-itm7b2b-" + s + "','PAY_ORDER_MISMATCH','IT-M7B2B',NOW(),2)");
    }

    /** 造一行 PLAN_READY(1) 计划草案；params 三关键键（order_id/amount/currency）按 digest v1 规则给。 */
    private static long seedPlan(long incidentId, int riskLevel, long orderId) {
        return seedPlan(incidentId, riskLevel, orderId, ACTION);
    }

    /** 同上，但显式指定 action（造「禁用档 / 未注册」计划的夹具）。 */
    private static long seedPlan(long incidentId, int riskLevel, long orderId, String action) {
        String params = "{\"order_id\":" + orderId + ",\"amount\":\"" + AMOUNT + "\",\"currency\":\"CNY\"}";
        return insertReturningId("INSERT INTO ops_repair_plan(incident_id,version,action,preconditions,params,"
                + "risk_level,reason,created_by) VALUES(" + incidentId + ",1,'" + action + "','{\"paid\":false}',"
                + q(params) + "," + riskLevel + ",'IT-M7B2B','agent')");
    }

    /**
     * 已支付订单关闭动作的计划：`params` 只带 `order_id` + `expect_status`（注册表 `params_schema` 就这两枚）。
     * 目标态由计划给定 ⇒ CAS 用精确 `expect_status`（与 `OpsOrderCloseDao.xml` 同一条件）。
     */
    /**
     * 种一条「同订单已 VERIFIED 的退款执行」：R1 起 close_paid_order 的执行前置要求它在（
     * OpsPreconditionEvaluator.countVerifiedRefundExecutions：退款动作的计划 + 执行 status=4 +
     * 执行 order_id 挂在同订单的退货申请上）。没有它，关闭已支付订单会 409 OPS_PRECONDITION_STALE。
     */
    private static void seedVerifiedRefundExecution(long orderId) {
        long applyId = insertReturningId("INSERT INTO oms_order_return_apply(order_id,status) VALUES("
                + orderId + ",2)");
        long refundIncidentId = seedIncident();
        long refundPlanId = insertReturningId(
                "INSERT INTO ops_repair_plan(incident_id,version,action,preconditions,params,risk_level,reason,created_by)"
                        + " VALUES(" + refundIncidentId + ",1,'execute_approved_refund','{}','{}',2,'IT-P2-refund','agent')");
        update("INSERT INTO ops_repair_execution(plan_id,plan_version,order_id,action,params_digest,"
                + "params_snapshot,idempotency_key,status,precheck_result,outcome_code,finished_at) VALUES("
                + refundPlanId + ",1," + applyId
                + ",'execute_approved_refund',REPEAT('a',64),'{}','IT-P2-refund:" + applyId
                + "',4,'{}','RECONCILED',NOW())");
    }

    private static long seedClosePlan(long incidentId, int riskLevel, long orderId, int expectStatus) {
        String params = "{\"order_id\":" + orderId + ",\"expect_status\":" + expectStatus + "}";
        return insertReturningId("INSERT INTO ops_repair_plan(incident_id,version,action,preconditions,params,"
                + "risk_level,reason,created_by) VALUES(" + incidentId + ",1,'" + ACTION_CLOSE_PAID_ORDER + "',"
                + "'{\"paid\":true}'," + q(params) + "," + riskLevel + ",'IT-M12A','agent')");
    }

    /** 收货状态动作的计划：params 只带 `order_id`（注册表 `params_schema` 只声明它）。 */
    private static long seedReceivePlan(long incidentId, long orderId) {
        String params = "{\"order_id\":" + orderId + "}";
        return insertReturningId("INSERT INTO ops_repair_plan(incident_id,version,action,preconditions,params,"
                + "risk_level,reason,created_by) VALUES(" + incidentId + ",1,'" + ACTION_RECEIVE_STATUS + "',"
                + "'{}'," + q(params) + ",2,'IT-P62-RECV','agent')");
    }

    /** 券动作的计划：params 只带 `order_id`（该动作 `params_schema` 只声明它，不塞 amount/currency）。 */
    private static long seedCouponPlan(long incidentId, int riskLevel, long orderId) {
        String params = "{\"order_id\":" + orderId + "}";
        return insertReturningId("INSERT INTO ops_repair_plan(incident_id,version,action,preconditions,params,"
                + "risk_level,reason,created_by) VALUES(" + incidentId + ",1,'" + ACTION_COUPON + "',"
                + "'{\"has_used_coupon\":true}'," + q(params) + "," + riskLevel + ",'IT-M10-CARD','agent')");
    }

    private static long[] newApprovedPlan(int riskLevel) {
        return newApprovedPlan(riskLevel, "human:ops");
    }

    /** 造「订单 + 事件 + 计划」，推到 APPROVED，返回 {orderId, incidentId, planId}。 */
    private static long[] newApprovedPlan(int riskLevel, String approver) {
        return newApprovedPlan(riskLevel, approver, ACTION);
    }

    /** 同上，但显式指定 action（禁用/未注册反证用例用）。 */
    private static long[] newApprovedPlan(int riskLevel, String approver, String action) {
        long orderId = seedOrder();
        long incidentId = seedIncident();
        long planId = seedPlan(incidentId, riskLevel, orderId, action);
        driveToApproved(planId, approver);
        return new long[]{orderId, incidentId, planId};
    }

    /** 造一张「该订单已核销的券」：`use_status=1` 且 `order_id/order_sn` 指向本单（D1 的检查对象）。 */
    private static long seedUsedCoupon(long orderId) {
        return insertReturningId("INSERT INTO sms_coupon_history(coupon_id,member_id,coupon_code,member_nickname,"
                + "get_type,create_time,use_status,use_time,order_id,order_sn)"
                + " VALUES(1,995604,'IT-COUPON-" + orderId + "','IT',1,NOW() - INTERVAL 1 HOUR,1,"
                + "NOW() - INTERVAL 1 HOUR," + orderId + ",'IT-COUPON-SN-" + orderId + "')");
    }

    /**
     * 造秒杀夹具三件套（场次 + 关联行 + 可选已购记录），返回 {@code {relationId, sessionId, productId}}。
     * DB 应然余量 = {@code totalStock − occupied}（occupied=0 时不插已购行 ⇒ SUM 为 NULL，IFNULL 归 0）。
     * 场次窗给 00:00:00~23:59:59 ⇒ `ttlSeconds`（场次结束 +30 分钟）恒为正，预热 CAS 可写。
     */
    private static long[] seedSeckillRelation(int totalStock, int occupied) {
        int s = SEED.incrementAndGet();
        long sessionId = 900_000L + s;
        long relationId = 800_000L + s;
        long productId = 700_000L + s;
        update("INSERT INTO sms_flash_promotion_session(id,name,start_time,end_time,status,create_time)"
                        + " VALUES(" + sessionId + ",'IT-M11-SECKILL','00:00:00','23:59:59',1,NOW())",
                "INSERT INTO sms_flash_promotion_product_relation(id,flash_promotion_id,flash_promotion_session_id,"
                        + "product_id,flash_promotion_price,flash_promotion_count,flash_promotion_limit,sort)"
                        + " VALUES(" + relationId + ",1," + sessionId + "," + productId + ",9.90," + totalStock + ",1,0)");
        if (occupied > 0) {
            update("INSERT INTO oms_seckill_purchase(member_id,session_id,product_id,product_sku_id,quantity,"
                    + "idempotency_key,cancelled,create_time)"
                    + " VALUES(995604," + sessionId + "," + productId + ",1," + occupied + ",'IT-M11-" + s + "',0,NOW())");
        }
        return new long[]{relationId, sessionId, productId};
    }

    /** 秒杀动作的计划：params 只带 `relation_id`（该动作 `params_schema` 只声明它，不塞 order_id/amount）。 */
    private static long seedSeckillPlan(long incidentId, int riskLevel, long relationId) {
        String params = "{\"relation_id\":" + relationId + "}";
        return insertReturningId("INSERT INTO ops_repair_plan(incident_id,version,action,preconditions,params,"
                + "risk_level,reason,created_by) VALUES(" + incidentId + ",1,'" + ACTION_SECKILL + "',"
                + "'{\"inconsistent\":true}'," + q(params) + "," + riskLevel + ",'IT-M11','agent')");
    }

    /** 秒杀余量键（唯一拼法走 `SeckillKeyUtil`；service 与 verifier 都用同一只键 ⇒ 断言才有对象）。 */
    private static String seckillKey(long sessionId, long productId) {
        return SeckillKeyUtil.stock(SECKILL_NAMESPACE, sessionId, productId);
    }

    /** 种 n 行 PENDING 失败账（异步重放动作的检查对象；product_id 各不同 ⇒ 按商品去重后仍 n 条）。 */
    private static long[] seedFailLogPending(int n) {
        long[] ids = new long[n];
        for (int i = 0; i < n; i++) {
            int s = SEED.incrementAndGet();
            long pid = 950_000L + s;
            ids[i] = pid;
            insertReturningId("INSERT INTO pms_es_sync_fail_log(product_id, fail_reason, attempted_action, attempts,"
                    + " last_error, status) VALUES(" + pid + ",'give_up','index',4,'IT-M11-ES-" + s + "','PENDING')");
        }
        return ids;
    }

    /** ES 重放动作的计划：params 只带 `limit`（该动作 `params_schema` 只声明它）。 */
    private static long seedEsReplayPlan(long incidentId, int riskLevel) {
        return insertReturningId("INSERT INTO ops_repair_plan(incident_id,version,action,preconditions,params,"
                + "risk_level,reason,created_by) VALUES(" + incidentId + ",1,'" + ACTION_ES_SYNC + "',"
                + "'{\"has_pending\":true}'," + q("{\"limit\":50}") + "," + riskLevel + ",'IT-M11','agent')");
    }

    /** 把 Redis 余量键种成指定值（正向用例要「Redis 与 DB 不一致」，否则服务提前返回、断言没对象）。 */
    private static void seedRedisRemaining(long sessionId, long productId, String value) {
        redis.opsForValue().set(seckillKey(sessionId, productId), value);
    }

    /**
     * 组 18 前置：把**当前**「应超时未关」的单全部先关掉 ⇒ 库里的超时集合从零开始，
     * 随后种进去的那几张夹具就是**唯一**的超时候选（否则别的组遗留的种子单会把 `batch_limit=1` 抢走 ⇒ 断言不确定）。
     * 组 18 是最大 {@code @Order}（最后跑）⇒ 这一步不会影响任何别的组的断言。
     */
    private static void closeAllOverdueOrdersNow() {
        long overtime = scalarLong("SELECT normal_order_overtime FROM oms_order_setting WHERE id = 1");
        update("UPDATE oms_order SET status=4 WHERE status=0 AND IFNULL(order_type,0)=0"
                + " AND create_time < DATE_SUB(NOW(), INTERVAL " + overtime + " MINUTE)");
    }

    /**
     * 造一行**确已超时**的待付款单：`create_time` 前推 {@code normal_order_overtime + 60} 分钟
     * （种子数据里 `normal_order_overtime` 是 **120** 分钟 ⇒ 前推 2 小时恰好压在边界上、
     * `create_time < NOW() - 120min` 为假 ⇒ 用「窗宽 + 60」现算，不写死时钟数）。
     */
    private static long seedOverdueOrder() {
        long orderId = STUB_ORDER.incrementAndGet();
        long overtime = scalarLong("SELECT normal_order_overtime FROM oms_order_setting WHERE id = 1");
        update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name,"
                + " receiver_phone, integration, growth)"
                + " VALUES (" + orderId + ", 995604, 'IT-M11-SWEEP-" + orderId + "',"
                + " NOW() - INTERVAL " + (overtime + 60) + " MINUTE,"
                + " 0, 2, 0, 1, " + AMOUNT + ", " + AMOUNT + ", 0, 0, 'IT-M11-SWEEP', '19900000000', 0, 0)");
        return orderId;
    }

    /** 超时关单扫描动作的计划：params 只带 `batch_limit`（该动作 `params_schema` 只声明它）。 */
    private static long seedSweepPlan(long incidentId, int riskLevel, int batchLimit) {
        String params = "{\"batch_limit\":" + batchLimit + "}";
        return insertReturningId("INSERT INTO ops_repair_plan(incident_id,version,action,preconditions,params,"
                + "risk_level,reason,created_by) VALUES(" + incidentId + ",1,'" + ACTION_SWEEP + "',"
                + "'{\"backlog\":true}'," + q(params) + "," + riskLevel + ",'IT-M11-SWEEP','agent')");
    }

    /**
     * 造一枚**真偏差**的 SKU：账面 {@code lock_stock} 写成一个不等于 Σ在途的数，再按 {@code inflightQty}
     * 造一张待付款未删除的订单 + 一条指向它的行。不碰 sku 98/102（那是数据里刻意保留的样本行）。
     */
    private static void seedLedgerSku(long sku, int lockStock, int inflightQty) {
        update("DELETE FROM oms_order_item WHERE order_id = " + LEDGER_ORDER,
                "DELETE FROM oms_order WHERE id = " + LEDGER_ORDER,
                "DELETE FROM pms_sku_stock WHERE id = " + sku);
        insertReturningId("INSERT INTO pms_sku_stock(id,product_id,sku_code,price,stock,lock_stock)"
                + " VALUES(" + sku + ",27,'IT-M11-6B-" + sku + "',99.00,100," + lockStock + ")");
        if (inflightQty > 0) {
            insertReturningId("INSERT INTO oms_order(id,member_id,order_sn,create_time,status,pay_type,order_type,"
                    + "source_type,total_amount,pay_amount,confirm_status,delete_status,receiver_name,"
                    + "receiver_phone,integration,growth) VALUES(" + LEDGER_ORDER + ",990301," + LEDGER_ORDER
                    + ",NOW() - INTERVAL 1 HOUR,0,2,0,1,9900,9900,0,0,'IT-M11-6B','19900000005',0,0)");
            insertReturningId("INSERT INTO oms_order_item(order_id,order_sn,product_id,product_sku_id,"
                    + "product_quantity,product_name,product_price,product_sku_code) VALUES(" + LEDGER_ORDER
                    + "," + LEDGER_ORDER + "," + sku + "," + sku + "," + inflightQty
                    + ",'IT-M11-6B 商品',99.00,'IT-M11-6B-" + sku + "')");
        }
    }

    /** 锁定账动作的计划：params 只有 {@code sku_id}（注册表 params_schema 声明的就这一枚，不塞目标值）。 */
    private static long seedLedgerPlan(long incidentId, int riskLevel, long sku) {
        String params = "{\"sku_id\":" + sku + "}";
        return insertReturningId("INSERT INTO ops_repair_plan(incident_id,version,action,preconditions,params,"
                + "risk_level,reason,created_by) VALUES(" + incidentId + ",1,'" + ACTION_LEDGER + "',"
                + "'{\"lock_ledger_mismatch\":true}'," + q(params) + "," + riskLevel
                + ",'IT-M11-6B','agent')");
    }

    /** 当前「应超时未关」单数（与验证器 W1 同谓词；用例侧复核读数，不替代判定集）。 */
    private static long overdueUnclosedNow() {
        long overtime = scalarLong("SELECT normal_order_overtime FROM oms_order_setting WHERE id = 1");
        return scalarLong("SELECT COUNT(*) FROM oms_order WHERE status=0 AND IFNULL(order_type,0)=0"
                + " AND create_time < DATE_SUB(NOW(), INTERVAL " + overtime + " MINUTE)");
    }

    /** 推到 {@code PRECHECKED(2)}（L1 免审批档的入口态；不进 AWAITING_APPROVAL）。 */
    private static void driveToPrechecked(long planId) {
        Map<String, String> a = callProc("ops_plan_transition", n(planId), "1", "2", q("human:ops"), q("precheck"));
        assertThat(a.get("result_code")).as("1→2 合法边").isEqualTo("TRANSITIONED");
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planId))
                .as("停在 PRECHECKED(2)").isEqualTo(2);
    }

    /** 计划状态机 1→2→3→4：批准唯一入口是 {@code ops_approve_plan}（不走 transition 判 3→4）。 */
    private static void driveToApproved(long planId, String approver) {
        Map<String, String> a = callProc("ops_plan_transition", n(planId), "1", "2", q("human:ops"), q("precheck"));
        assertThat(a.get("result_code")).as("1→2 合法边").isEqualTo("TRANSITIONED");
        Map<String, String> b = callProc("ops_plan_transition", n(planId), "2", "3", q("human:ops"), q("submit"));
        assertThat(b.get("result_code")).as("2→3 合法边（发资格位）").isEqualTo("TRANSITIONED");
        assertThat(b.get("approval_eligible")).as("2→3 之后资格位=1").isEqualTo("1");
        Map<String, String> c = callProc("ops_approve_plan", n(planId), "1", q(approver), "1");
        assertThat(c.get("result_code")).as("批准唯一入口 ⇒ APPROVED").isEqualTo("APPROVED");
        assertThat(scalarLong("SELECT status FROM ops_repair_plan WHERE id=" + planId)).as("落在 APPROVED(4)").isEqualTo(4);
    }

    /**
     * 种一条「租约已过期的 EXECUTING」：计划推到 EXECUTING(4→5) + 订单已付 + 回执已写 + 执行行(status=1,fence=0)
     * + attempt 审计 —— 正是崩溃超时恢复协议要捡的形状。返回 {planId, executionId, orderId}。
     */
    private static long[] seedExpiredExecuting() {
        long orderId = seedOrder();
        long incidentId = seedIncident();
        long planId = seedPlan(incidentId, 2, orderId);
        driveToApproved(planId, "human:ops");
        Map<String, String> t = callProc("ops_plan_transition", n(planId), "4", "5", q("seed"), q("executing"));
        assertThat(t.get("result_code")).as("4→5 合法边").isEqualTo("TRANSITIONED");
        String serviceKey = planId + ":" + ACTION + ":1";
        // 远端副作用已在崩溃前提交：订单已付 + 回执已写
        update("UPDATE oms_order SET status=1, pay_type=1, payment_time=NOW() WHERE id=" + orderId);
        update("INSERT INTO ops_reconcile_receipt(idempotency_key,request_digest,order_id,action,order_status_after,"
                + "payment_time) VALUES(" + q(serviceKey) + ",REPEAT('a',64)," + orderId + "," + q(ACTION)
                + ",1,NOW())");
        String params = "{\"order_id\":" + orderId + "}";
        long execId = insertReturningId("INSERT INTO ops_repair_execution(plan_id,plan_version,order_id,action,"
                + "params_digest,params_snapshot,preconditions_snapshot,idempotency_key,precheck_result)"
                + " VALUES(" + planId + ",1," + orderId + "," + q(ACTION) + ",REPEAT('a',64)," + q(params)
                + ",'{\"paid\":true}'," + q(serviceKey) + ",'{\"all\":true}')");
        // 租约过期（恢复扫描的候选条件）
        update("UPDATE ops_repair_execution SET recovery_lease_until = NOW() - INTERVAL 1 HOUR WHERE id=" + execId);
        // attempt 审计（V6 要它 ≥1）
        update("INSERT INTO ops_audit_event(incident_id,actor,action,before_state,after_state,detail,event_key)"
                + " VALUES(" + incidentId + ",'svc:gateway','EXECUTE','4','5','{}',"
                + q("exec:" + execId + ":attempt:0") + ")");
        return new long[]{planId, execId, orderId};
    }

    /** 组 2 异键夹具：直插一条「异键」执行行（leaseLiteral 控制租约列，避免被恢复扫描捡走）。 */
    private static void insertExecutionFixture(long planId, long orderId, String idemKey, String leaseLiteral) {
        String params = "{\"order_id\":" + orderId + "}";
        long execId = insertReturningId("INSERT INTO ops_repair_execution(plan_id,plan_version,order_id,action,"
                + "params_digest,params_snapshot,preconditions_snapshot,idempotency_key,precheck_result)"
                + " VALUES(" + planId + ",1," + orderId + "," + q(ACTION) + ",REPEAT('a',64)," + q(params)
                + ",'{\"paid\":true}'," + q(idemKey) + ",'{\"all\":true}')");
        update("UPDATE ops_repair_execution SET recovery_lease_until = " + leaseLiteral + " WHERE id=" + execId);
    }

    // ------------------------------------------------------------------
    // 工装：CALL / 种子 / 回读
    // ------------------------------------------------------------------

    /** 真实 SQL 字面量拼装（入参一律收 SQL 字面量，不让驱动去猜类型）；断言每枚过程只返回一枚一行结果集。 */
    private static Map<String, String> callProc(String routine, String... literalArgs) {
        String sql = "CALL mall." + routine + "(" + String.join(",", literalArgs) + ")";
        try (Connection c = root(); Statement s = c.createStatement()) {
            boolean hasRs = s.execute(sql);
            assertThat(hasRs).as("%s 必须返回结果集（每枚过程只返回一枚结果集）", routine).isTrue();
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

    private static long insertReturningId(String sql) {
        try (Connection c = root();
             PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                assertThat(rs.next()).as("自增主键必须能取回：%s", trim(sql, 120)).isTrue();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("插入未取回主键：" + e.getMessage() + " / " + trim(sql, 160), e);
        }
    }

    private static void update(String... statements) {
        try (Connection c = root(); Statement s = c.createStatement()) {
            for (String sql : statements) {
                s.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("夹具 SQL 执行失败：" + e.getMessage(), e);
        }
    }

    /** 需要行数的夹具/桩写（CAS 桩用它区分「1 行 = 真修」与「0 行 = 已一致/状态不符」）。 */
    private static int updateCount(String sql) {
        try (Connection c = root(); Statement s = c.createStatement()) {
            return s.executeUpdate(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("夹具 SQL 执行失败：" + e.getMessage() + " / " + trim(sql, 160), e);
        }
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

    private static String readExec(long executionId, String column) {
        try (Connection c = root(); PreparedStatement ps = c.prepareStatement(
                "SELECT " + column + " FROM ops_repair_execution WHERE id = ?")) {
            ps.setLong(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("execution %s 必须在库里", executionId).isTrue();
                return rs.getString(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("回读 execution 失败：" + e.getMessage(), e);
        }
    }

    private static String validPrecheck(long planId, int version) {
        return gateway.signPrecheck(planId, version, System.currentTimeMillis());
    }

    private static String q(String raw) {
        return "'" + raw.replace("'", "''") + "'";
    }

    private static String n(long v) {
        return String.valueOf(v);
    }

    private static int countMatches(Pattern p, String text) {
        return ItSql.countMatches(p, text);
    }

    private static String trim(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String randomSecret() {
        return "it-" + java.util.UUID.randomUUID().toString().replace("-", "");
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
