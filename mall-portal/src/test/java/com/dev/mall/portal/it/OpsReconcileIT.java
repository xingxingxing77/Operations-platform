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
 * 受控修复执行接口 {@code POST /internal/ops/reconcile/order-payment} 的集成测试。
 * 该接口供运营侧把"长期待付款、但渠道侧实际已支付"的订单修复为已支付，整个修复在单个事务内按固定顺序推进：
 * 取授权锁（存储过程 {@code ops_lock_execution_auth}）→ 回执核验 → 退款复查 → 锁订单行 → 权威读数校验 →
 * 再次退款复查 → CAS 式改单（复用 {@code PaymentIdempotentGuard#markPaidById} 的主键条件更新）→
 * 写成功回执 → 提交；任何一步失败整个事务回滚，不允许部分生效。
 *
 * <p>"不存在进行中退款"无法靠锁序保证：退款创建路径（{@code AlipayRefundServiceImpl}）并不拿订单锁，
 * 只执行 {@code UPDATE oms_order_return_apply … WHERE refund_trade_no IS NULL}。因此实现为两次只读复查
 * （取授权锁后、锁订单行后各一次），任一次发现进行中退款即以 {@code PRECONDITION_FAILED: REFUND_IN_PROGRESS}
 * 拒绝并写审计事件。
 *
 * <p>覆盖场景：成功路径（订单 0→1、锁定库存扣减、写成功回执）；订单金额与执行记录登记金额不一致（拒绝且零写入）；
 * 同幂等键重放（返回 {@code IDEMPOTENT_SKIP}，零副作用）；订单状态不符（已关闭时返回 {@code ORDER_CLOSED}）；
 * 零行分类（订单已被他方支付 ⇒ {@code ALREADY_PAID_OTHER}，不写本次修复的成功回执）；授权栅栏不符
 * （{@code EXECUTION_NOT_AUTHORIZED}，零写入）；以及锁后复查发现进行中退款（拒绝并审计）。
 * 并发同键、响应丢失后的复查、退款并发时序三类场景本类未覆盖。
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

    /** 共用的夹具库按基础 mall.sql 建库，不含 ops_* 修复表，由本类自建；不改共用的中间件夹具。 */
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
        // 表与存储过程各自独立判断存在性，不能用"表已存在"提前返回——容器可能被复用，表在而过程不在。
        ensureAuthProcedure();
    }

    /**
     * 夹具库还需要授权存储过程 {@code ops_lock_execution_auth}（表建自 upgrade-ops-tables.sql，过程定义在
     * upgrade-ops-user.sql）。那份脚本不能整份执行（含 {@code DELIMITER} 切换，且占位符未替换时会中止），
     * 因此只抽出其中那条 CREATE PROCEDURE 语句（从 {@code CREATE} 到行首 {@code END}）单独执行——
     * 用的仍是产品脚本里的原始定义，不是测试自造的替身。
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
        // 三处改写才能在夹具库建出该过程（库名是 mall_it，且没有 ops_definer 账号）：
        // 去掉 DEFINER 子句（夹具库没有该账号）、去掉 mall. 库名前缀、把脚本自定义的结尾 $$ 换成普通分号。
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

    /** 按给定状态插入一条订单及其订单项，并保证所用 SKU 的 lock_stock ≥ 1，让"扣减锁定库存"那步能通过守卫。 */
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
            // "他方已付"夹具要带 payment_time：零行分类规则是 status=1 且有支付时间时归为 ALREADY_PAID_OTHER。
            jdbc.update("UPDATE oms_order SET payment_time = NOW() WHERE id = ?", ORDER_ID);
        }
    }

    /** 插入一条指定状态与栅栏值的修复执行记录；params_snapshot 是授权时确定的执行参数，其中的金额是执行比对的权威依据。 */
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
        // 造不一致的正确位置是订单金额与执行记录里登记的金额；请求体的 expect_amount 只作身份线索，
        // 执行依据取执行记录里的值，改它本就不该有影响。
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

    /** 把订单金额改成与执行记录登记的金额不一致，用于金额不一致场景的零写入验证。 */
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
