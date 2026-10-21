package com.dev.mall.portal.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.util.StreamUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MO-M6 判据（`Plan1/cards/M6`，04 §B2）：**受控修复执行** `POST /internal/ops/reconcile/order-payment`。
 *
 * <p><b>事务序</b>（04 §B2 定稿）：授权锁（`ops_lock_execution_auth`）→ 回执核验 → 退款复查#1 →
 * 锁订单行 → 权威读数校验 → 退款复查#2 → CAS（既有 `PaymentIdempotentGuard#markPaidById`，即 `markPaidById` 主键语句）
 * → 写成功回执 → 提交；**任何失败整事务回滚、零部分生效**。
 *
 * <p>🔴 **本卡与卡的原设计有一处口径差异（用户 8.10 拍板案 (A)）**：原设计想用「锁 `oms_order` 行的统一锁序」
 * 来保证「无进行中退款」，但**退款创建路径根本不拿那把锁**（`AlipayRefundServiceImpl` 无 `@Transactional`，
 * 只 `UPDATE oms_order_return_apply … WHERE refund_trade_no IS NULL`）⇒ 改为「**两次只读复查 + 检出即拒 + 审计**」：
 * 锁前查一次、锁后再查一次，任一次见到进行中退款即拒（`PRECONDITION_FAILED: REFUND_IN_PROGRESS`）并落审计。
 *
 * <p>本批落 **六格**（卡八组里的核心）：① 成功路径（status 0→1 + 库存扣减 + 回执）② 金额不一致（零写）
 * ③ 幂等重放（`IDEMPOTENT_SKIP`、零副作用）④ 状态冲突（`CONCURRENT_STATE_CHANGE`）⑤ 零行分类（他方已付 ⇒
 * `ALREADY_PAID_OTHER`，⛔ 不记本次成功）⑥ 授权失败（`EXECUTION_NOT_AUTHORIZED`、零写）。
 * 🟡 卡里的其余三组（并发同键 / 响应丢失复查 / 退款并发时序）**本批未覆盖**，留后续批——见日志 §五。
 */
@Tag("integration")
@ActiveProfiles("it")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-m6-reconcile-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
        "mall.order.timeout-cancel.enabled=false",
})
@AutoConfigureMockMvc
class OpsReconcileIT {

    private static final String TOKEN = "it-m6-reconcile-placeholder-not-a-secret";
    private static final String PATH = "/internal/ops/reconcile/order-payment";
    private static final long ORDER_ID = 995_600L;
    private static final long ORDER_SN = 995_601L;
    private static final long EXECUTION_ID = 995_602L;
    private static final long PLAN_ID = 995_603L;
    private static final String IDEM_KEY = "995603:reconcile_order_payment:1";
    private static final String AMOUNT = "10.00";
    private static final String TEST_ONLY_JWT_SECRET = "it-m6-transient-" + UUID.randomUUID();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.start();
        registry.add("spring.datasource.url", MallMysqlContainer::jdbcUrl);
        registry.add("spring.datasource.username", MallMysqlContainer::username);
        registry.add("spring.datasource.password", MallMysqlContainer::password);
        registry.add("spring.data.redis.host", PortalItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(PortalItMiddleware.redisPort()));
        registry.add("spring.rabbitmq.host", PortalItMiddleware::rabbitHost);
        registry.add("spring.rabbitmq.port", () -> String.valueOf(PortalItMiddleware.rabbitPort()));
        registry.add("spring.rabbitmq.username", PortalItMiddleware::rabbitUsername);
        registry.add("spring.rabbitmq.password", PortalItMiddleware::rabbitPassword);
        registry.add("spring.rabbitmq.virtual-host", () -> "/");
        registry.add("sa-token.jwt-secret-key", () -> TEST_ONLY_JWT_SECRET);
    }

    /** 🔴 portal 的 IT 夹具库是 mall.sql 那套（**不含 ops_ 九表**）⇒ 本类自带灌表（⛔ 不改既有中间件）。 */
    @BeforeAll
    void ensureOpsSchema() throws Exception {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables"
                + " WHERE table_schema = DATABASE() AND table_name = 'ops_repair_execution'", Integer.class);
        if (n == null || n == 0) {
            String sql = StreamUtils.copyToString(
                    new FileSystemResource("../document/sql/upgrade-ops-tables.sql").getInputStream(),
                    StandardCharsets.UTF_8);
            for (String stmt : sql.split(";")) {
                String s = stmt.trim();
                if (s.isEmpty() || s.startsWith("--") || s.toUpperCase().startsWith("DELIMITER")) {
                    continue;
                }
                try {
                    jdbc.execute(s);
                } catch (Exception ignored) {
                    // 幂等灌表：DROP/CREATE/INDEX 混排时忽略"已存在"
                }
            }
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables"
                    + " WHERE table_schema = DATABASE() AND table_name = 'ops_repair_execution'", Integer.class))
                    .as("夹具库必须能建出 ops 表").isGreaterThan(0);
        }
        // 🔴 两件事**各自判各自的存在性**，⛔ 不用"表存在"当提前返回（容器可能被复用 ⇒ 表在、过程不在）
        ensureAuthProcedure();
    }

    /**
     * 🔴 夹具库还要有**授权过程** `ops_lock_execution_auth`（表在 `upgrade-ops-tables.sql`，过程在
     * `upgrade-ops-user.sql` 的 §3 段）。⛔ 不能整份灌那份脚本（它有 `DELIMITER` 与「占位符未替换即中止」的闸），
     * 所以这里**只抽出那一枚 CREATE 语句**（从 `CREATE` 到顶格 `END;`）单独执行 —— 验的是**产品件本身**，不是替身。
     */
    private void ensureAuthProcedure() throws Exception {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.routines"
                + " WHERE routine_schema = DATABASE() AND routine_name = 'ops_lock_execution_auth'", Integer.class);
        if (n != null && n > 0) {
            return;
        }
        String sql = StreamUtils.copyToString(
                new FileSystemResource("../document/sql/upgrade-ops-user.sql").getInputStream(),
                StandardCharsets.UTF_8);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?is)CREATE\\s+DEFINER[^\\n]*PROCEDURE[^\\n]*ops_lock_execution_auth.*?\\nEND\\s*\\$\\$")
                .matcher(sql);
        assertThat(m.find()).as("必须在产品脚本里找到 ops_lock_execution_auth 的 CREATE 语句").isTrue();
        // 🔴 三处必须改写才能落进夹具库（库名是 `mall_it`、且没有 `ops_definer` 账号）：
        //    ① 去掉 `DEFINER = ops_definer@%`（夹具库没这个账号）② 去掉 `mall.` schema 前缀
        //    ③ 结尾的 `$$` 是脚本自己的 DELIMITER ⇒ 换成普通 `;`
        String ddl = m.group()
                .replaceAll("(?is)^CREATE\\s+DEFINER\\s*=\\s*`[^`]+`@`[^`]+`\\s*", "CREATE ")
                .replace("`mall`.", "")
                .replace("mall.", "")
                .replaceAll("(?s)\\$\\$\\s*$", ";");
        jdbc.execute(ddl);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.routines"
                + " WHERE routine_schema = DATABASE() AND routine_name = 'ops_lock_execution_auth'", Integer.class))
                .as("授权过程必须真的建进夹具库").isGreaterThan(0);
    }

    private long skuId;

    /** 造：待付款订单 + 一条订单商品（并保证该 SKU 的 lock_stock ≥ 1，让"扣锁定库存"那步能过守卫）。 */
    private void seedPendingOrder(int orderStatus) {
        jdbc.update("DELETE FROM ops_reconcile_receipt WHERE order_id = ?", ORDER_ID);
        jdbc.update("DELETE FROM ops_repair_execution WHERE id = ?", EXECUTION_ID);
        jdbc.update("DELETE FROM oms_order_item WHERE order_id = ?", ORDER_ID);
        jdbc.update("DELETE FROM oms_order WHERE id = ?", ORDER_ID);
        Long sku = jdbc.queryForObject("SELECT id FROM pms_sku_stock WHERE id NOT IN (98, 102) ORDER BY id LIMIT 1", Long.class);
        assertThat(sku).as("夹具库要有至少一行 pms_sku_stock").isNotNull();
        skuId = sku;
        jdbc.update("UPDATE pms_sku_stock SET lock_stock = GREATEST(IFNULL(lock_stock, 0), 1),"
                + " stock = GREATEST(IFNULL(stock, 0), 1) WHERE id = ?", sku);
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone,"
                + " integration, growth)"
                + " VALUES (?, 995604, ?, NOW() - INTERVAL 1 HOUR, ?, 2, 0, 1, ?, ?, 0, 0, 'IT-M6', '19900000003', 0, 0)",
                ORDER_ID, ORDER_SN, orderStatus, new BigDecimal(AMOUNT), new BigDecimal(AMOUNT));
        jdbc.update("INSERT INTO oms_order_item (order_id, order_sn, product_id, product_sku_id, product_quantity,"
                + " product_name, product_price, product_sku_code)"
                + " VALUES (?, ?, 1, ?, 1, 'IT-M6 商品', ?, 'IT-M6-SKU')",
                ORDER_ID, ORDER_SN, sku, new BigDecimal(AMOUNT));
        if (orderStatus == 1) {
            // 「他方已付」的夹具要带 payment_time（04 §B2 零行分类表：`status=1` **+ payment_time** ⇒ ALREADY_PAID_OTHER）
            jdbc.update("UPDATE oms_order SET payment_time = NOW() WHERE id = ?", ORDER_ID);
        }
    }

    /** 造：EXECUTING 的执行记录（冻结字段齐全；`params_snapshot.amount` = 本次执行的权威金额）。 */
    private void seedExecution(int executionStatus, int fence, String frozenAmount) {
        jdbc.update("DELETE FROM ops_repair_execution WHERE id = ?", EXECUTION_ID);
        jdbc.update("INSERT INTO ops_repair_execution (id, plan_id, plan_version, order_id, action, params_digest,"
                + " params_snapshot, idempotency_key, status, precheck_result, fence)"
                + " VALUES (?, ?, 1, ?, 'reconcile_order_payment', REPEAT('a', 64), ?, ?, ?, JSON_OBJECT(), ?)",
                EXECUTION_ID, PLAN_ID, ORDER_ID,
                "{\"amount\":\"" + frozenAmount + "\",\"pay_type\":2}", IDEM_KEY, executionStatus, fence);
    }

    private String body(String expectAmount, Integer expectFence) {
        return "{\"order_id\":" + ORDER_ID + ",\"expect_amount\":\"" + expectAmount + "\",\"plan_id\":" + PLAN_ID
                + ",\"execution_id\":" + EXECUTION_ID + ",\"plan_version\":1,\"expect_fence\":" + expectFence + "}";
    }

    private void call(String expectAmount, Integer fence) throws Exception {
        mockMvc.perform(post(PATH)
                        .header("X-Mall-Internal-Token", TOKEN)
                        .header("X-Mall-Idempotency-Key", IDEM_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(expectAmount, fence)));
    }

    private Integer orderStatus() {
        return jdbc.queryForObject("SELECT status FROM oms_order WHERE id = ?", Integer.class, ORDER_ID);
    }

    private int receiptCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ops_reconcile_receipt WHERE idempotency_key = ?",
                Integer.class, IDEM_KEY);
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM ops_reconcile_receipt WHERE order_id = ?", ORDER_ID);
        jdbc.update("DELETE FROM ops_repair_execution WHERE id = ?", EXECUTION_ID);
        jdbc.update("DELETE FROM oms_order_item WHERE order_id = ?", ORDER_ID);
        jdbc.update("DELETE FROM oms_order WHERE id = ?", ORDER_ID);
    }

    @Test
    @DisplayName("M6①：成功路径 —— 订单 0→1、锁定库存释放、成功回执落库 ⇒ RECONCILED")
    void successPathReconciles() throws Exception {
        seedPendingOrder(0);
        seedExecution(1, 1, AMOUNT);
        int lockBefore = jdbc.queryForObject("SELECT lock_stock FROM pms_sku_stock WHERE id = ?", Integer.class, skuId);

        mockMvc.perform(post(PATH)
                        .header("X-Mall-Internal-Token", TOKEN)
                        .header("X-Mall-Idempotency-Key", IDEM_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(AMOUNT, 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.result").value("RECONCILED"));

        assertThat(orderStatus()).as("status 0→1").isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT payment_time FROM oms_order WHERE id = ?", ORDER_ID).get("payment_time")).isNotNull();
        assertThat(receiptCount()).as("成功路径必须写回执").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT lock_stock FROM pms_sku_stock WHERE id = ?", Integer.class, skuId))
                .as("锁定库存应被释放 1").isEqualTo(lockBefore - 1);
    }

    @Test
    @DisplayName("M6②：订单金额 ≠ 冻结期望金额 ⇒ 409 PRECONDITION_FAILED 且订单仍 0、无部分写入（零写）")
    void amountMismatchIsZeroWrite() throws Exception {
        // 🔴 金额不一致的**正确造法**：让**订单金额**与**冻结参数**不一致（⛔ 不是让请求体不一致 ——
        //    请求体的 expect_amount 只作身份线索，执行依据取冻结值，改它本来就不该有影响）
        seedPendingOrder(0);
        seedPendingOrderWithAmount("99.99");
        seedExecution(1, 1, AMOUNT);

        mockMvc.perform(post(PATH)
                        .header("X-Mall-Internal-Token", TOKEN)
                        .header("X-Mall-Idempotency-Key", IDEM_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("99.99", 1)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.data.code").value("PRECONDITION_FAILED"))
                .andExpect(jsonPath("$.data.failed[0]").value("AMOUNT_MISMATCH"));

        assertThat(orderStatus()).as("被拒后订单必须仍是待付款").isZero();
        assertThat(receiptCount()).as("失败路径⛔ 不得写回执（防假幂等）").isZero();
    }

    /** 把订单金额改成与冻结参数不一致（用于 M6② 的零写判据）。 */
    private void seedPendingOrderWithAmount(String amount) {
        jdbc.update("UPDATE oms_order SET total_amount = ?, pay_amount = ? WHERE id = ?",
                new BigDecimal(amount), new BigDecimal(amount), ORDER_ID);
    }

    @Test
    @DisplayName("M6③：幂等重放 ⇒ 200 IDEMPOTENT_SKIP 且零副作用（payment_time 不变）")
    void replayIsIdempotentSkip() throws Exception {
        seedPendingOrder(0);
        seedExecution(1, 1, AMOUNT);
        call(AMOUNT, 1);
        Object firstPaymentTime = jdbc.queryForMap("SELECT payment_time FROM oms_order WHERE id = ?", ORDER_ID).get("payment_time");

        mockMvc.perform(post(PATH)
                        .header("X-Mall-Internal-Token", TOKEN)
                        .header("X-Mall-Idempotency-Key", IDEM_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(AMOUNT, 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("IDEMPOTENT_SKIP"));

        assertThat(jdbc.queryForMap("SELECT payment_time FROM oms_order WHERE id = ?", ORDER_ID).get("payment_time"))
                .as("重放不得改写 payment_time").isEqualTo(firstPaymentTime);
        assertThat(receiptCount()).as("回执仍是那一条").isEqualTo(1);
    }

    @Test
    @DisplayName("M6④：订单已关闭(status=4) ⇒ 409 ORDER_CLOSED（零写；04 §B2 零行分类表）")
    void closedOrderIsOrderClosed() throws Exception {
        seedPendingOrder(4);
        seedExecution(1, 1, AMOUNT);

        mockMvc.perform(post(PATH)
                        .header("X-Mall-Internal-Token", TOKEN)
                        .header("X-Mall-Idempotency-Key", IDEM_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(AMOUNT, 1)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("ORDER_CLOSED"));

        assertThat(orderStatus()).as("已关闭的订单不许被改回已支付").isEqualTo(4);
        assertThat(receiptCount()).isZero();
    }

    @Test
    @DisplayName("M6⑤：零行分类 —— 他方已付(status=1) ⇒ 200 ALREADY_PAID_OTHER 且⛔不记本次修复成功")
    void alreadyPaidByOtherIsClassified() throws Exception {
        seedPendingOrder(1);
        seedExecution(1, 1, AMOUNT);

        mockMvc.perform(post(PATH)
                        .header("X-Mall-Internal-Token", TOKEN)
                        .header("X-Mall-Idempotency-Key", IDEM_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(AMOUNT, 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("ALREADY_PAID_OTHER"))
                .andExpect(jsonPath("$.data.outcome_code").value("ALREADY_PAID_OTHER"));

        assertThat(receiptCount()).as("他方完成⛔ 不写本次成功回执").isZero();
    }

    @Test
    @DisplayName("M6⑥：授权失败（fence 不符）⇒ 409 EXECUTION_NOT_AUTHORIZED 且订单/回执零变化")
    void fenceMismatchIsNotAuthorized() throws Exception {
        seedPendingOrder(0);
        seedExecution(1, 7, AMOUNT);
        Object before = jdbc.queryForMap("SELECT status, payment_time FROM oms_order WHERE id = ?", ORDER_ID);

        mockMvc.perform(post(PATH)
                        .header("X-Mall-Internal-Token", TOKEN)
                        .header("X-Mall-Idempotency-Key", IDEM_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(AMOUNT, 1)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("EXECUTION_NOT_AUTHORIZED"));

        assertThat(jdbc.queryForMap("SELECT status, payment_time FROM oms_order WHERE id = ?", ORDER_ID))
                .as("授权不通过 ⇒ 订单零变化").isEqualTo(before);
        assertThat(receiptCount()).isZero();
    }

    @Test
    @DisplayName("M6⑦（用户 8.10 案(A)）：锁后复查见到进行中退款 ⇒ 拒 + 审计（REFUND_IN_PROGRESS）")
    void refundInProgressIsRejectedAndAudited() throws Exception {
        seedPendingOrder(0);
        seedExecution(1, 1, AMOUNT);
        jdbc.update("DELETE FROM oms_order_return_apply WHERE order_id = ?", ORDER_ID);
        jdbc.update("INSERT INTO oms_order_return_apply (order_id, company_address_id, return_name, status, create_time,"
                + " refund_status, refund_trade_no) VALUES (?, 1, 'IT-M6', 0, NOW(), 0, ?)",
                ORDER_ID, "RF-IT-M6-1");

        mockMvc.perform(post(PATH)
                        .header("X-Mall-Internal-Token", TOKEN)
                        .header("X-Mall-Idempotency-Key", IDEM_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(AMOUNT, 1)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("PRECONDITION_FAILED"))
                .andExpect(jsonPath("$.data.failed[0]").value("REFUND_IN_PROGRESS"));

        assertThat(orderStatus()).as("有进行中退款 ⇒ 不许修").isZero();
        assertThat(receiptCount()).isZero();
        Map<String, Object> audit = jdbc.queryForMap("SELECT actor, action FROM ops_audit_event"
                + " WHERE event_key = ? ORDER BY id DESC LIMIT 1", "reconcile_refund_guard:" + IDEM_KEY);
        assertThat(audit.get("action")).as("检出即拒必须落审计").isEqualTo("REFUND_IN_PROGRESS");
        jdbc.update("DELETE FROM oms_order_return_apply WHERE order_id = ?", ORDER_ID);
        jdbc.update("DELETE FROM ops_audit_event WHERE event_key = ?", "reconcile_refund_guard:" + IDEM_KEY);
    }
}
