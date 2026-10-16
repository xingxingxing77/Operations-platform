package com.dev.mall.portal.it;

import com.dev.mall.portal.dao.PortalOrderDao;
import com.dev.mall.portal.service.OpsReconcileService;
import com.dev.mall.portal.service.impl.OpsReconcileServiceImpl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MO-M11-6b（D104-1）判据：库存锁定账**修复口**的写半（{@code reconcile_stock_lock_ledger}）。
 *
 * <p>这个口唯一的业务含义是「把 {@code pms_sku_stock.lock_stock} 重算成 Σ在途」，所以判据就钉这三件事：
 * <ol>
 *   <li><b>目标值来自重算，⛔ 不来自请求体</b>（注册表 {@code params_schema} 只声明 {@code sku_id}）；
 *       重算口径必须与 admin 侧只读对账口逐字同源 ⇒ 用「已付款单 / 已软删单的行量<b>不</b>计入」这一格钉住
 *       （只钉「算出来了」不钉「算的是这批」，口径写错时照样绿）。</li>
 *   <li><b>证据行 sku 98(-24) / 102(-8) 硬拒</b>（AGENTS.md §2）：服务层预检与 SQL 的 WHERE 各一道，
 *       所以有两条腿 —— 走服务口的腿钉错误码，<b>直调 DAO 的腿</b>绕开预检、唯一承重的就是 SQL 里那句
 *       {@code id NOT IN (98, 102)}（没有这条腿，摘掉 WHERE 那一刀不会让任何断言变红）。</li>
 *   <li><b>CAS 只许「从我刚读到的那一档改出去」</b>：错 {@code expectCurrent} ⇒ 0 行。</li>
 * </ol>
 *
 * <p>🔴 本表**没挂进** {@code MallMysqlContainer.SCHEMA_SCRIPTS} 之外的一切共享夹具改动：夹具只加行
 * （{@code pms_sku_stock} / {@code oms_order} / {@code oms_order_item}，id 全在 990_00x 段），
 * ⛔ 不动 {@code pms_sku_stock} 的 98/102 两行（那是证据本体，只读它、绝不写它）。
 * 🟡 未覆盖：{@code POST /internal/ops/reconcile/stock-lock-ledger} 的**运行时**双门读数
 * （内部令牌 401 / {@code mall.ops.enabled=false} 404）—— 沿用 7c 的口径：本口挂在既有
 * {@code InternalOpsReconcileController} 类下，类级门控与前缀守卫由该类已有 IT 断言过，
 * 本批新增的是类内一个方法 ⇒ 结构级成立；补运行时档要再起第二枚舱，另立一批。
 */
@Tag("integration")
@ActiveProfiles("it")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-m116b-placeholder-not-a-secret",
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
class StockLockLedgerReconcileIT {

    /** 夹具专用号段（⛔ 不撞 98/102，也不撞种子里的任何一行）。 */
    private static final long SKU = 990_001L;
    private static final long SKU_OTHER = 990_002L;
    private static final long SKU_MISSING = 990_999L;
    private static final long ORDER_BASE = 990_100L;
    private static final long EVIDENCE_SKU_A = 98L;
    private static final long EVIDENCE_SKU_B = 102L;
    private static final String TEST_ONLY_JWT_SECRET = "it-m116b-transient-" + UUID.randomUUID();

    @Autowired
    private OpsReconcileService opsReconcileService;
    @Autowired
    private PortalOrderDao portalOrderDao;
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

    /** 前置自证：本批 ⛔ 零 DDL，夹具库用共享的 mall.sql 那套；两枚证据行必须逐字在位（不在 ⇒ 判据没对象）。 */
    @BeforeAll
    void assertEvidenceRowsAreInSitu() {
        assertThat(scalarLock(EVIDENCE_SKU_A)).as("夹具库里证据行 98 的 -24 在位").isEqualTo(-24);
        assertThat(scalarLock(EVIDENCE_SKU_B)).as("阳性对照：另一枚证据行 102 的 -8 也在位").isEqualTo(-8);
    }

    @AfterEach
    void cleanFixtures() {
        jdbc.update("DELETE FROM oms_order_item WHERE order_id >= ? AND order_id < ?", ORDER_BASE, ORDER_BASE + 100);
        jdbc.update("DELETE FROM oms_order WHERE id >= ? AND id < ?", ORDER_BASE, ORDER_BASE + 100);
        jdbc.update("DELETE FROM pms_sku_stock WHERE id IN (?, ?)", SKU, SKU_OTHER);
    }

    // ------------------------------------------------------------------ 夹具

    private void seedSku(long id, int lockStock, int stock) {
        jdbc.update("INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock)"
                        + " VALUES (?, 27, ?, 99.00, ?, ?)",
                id, "IT-M116B-" + id, stock, lockStock);
    }

    /** 造一张订单 + 一条指向我方 SKU 的行；{@code status}/{@code deleteStatus} 由用例给（口径格要用）。 */
    private void seedOrderWithItem(long orderSeq, long sku, int qty, int status, int deleteStatus) {
        long orderId = ORDER_BASE + orderSeq;
        long orderSn = 990_100_000L + orderSeq;
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                        + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name,"
                        + " receiver_phone, integration, growth)"
                        + " VALUES (?, 990100, ?, NOW() - INTERVAL 1 HOUR, ?, 2, 0, 1, ?, ?, 0, ?, 'IT-M116B',"
                        + " '19900000004', 0, 0)",
                orderId, orderSn, status, new BigDecimal(qty * 99), new BigDecimal(qty * 99), deleteStatus);
        jdbc.update("INSERT INTO oms_order_item (order_id, order_sn, product_id, product_sku_id, product_quantity,"
                        + " product_name, product_price, product_sku_code)"
                        + " VALUES (?, ?, 27, ?, ?, 'IT-M116B 商品', 99.00, ?)",
                orderId, orderSn, sku, qty, "IT-M116B-" + sku);
        if (status == 1) {
            jdbc.update("UPDATE oms_order SET payment_time = NOW() WHERE id = ?", orderId);
        }
    }

    /** 拒执体的两层：`code`=PRECONDITION_FAILED，`failed` 里点名是哪一枚缺参。 */
    private static boolean isPreconditionFailed(Throwable e, String reason) {
        if (!(e instanceof OpsReconcileServiceImpl.Rejected)) {
            return false;
        }
        OpsReconcileServiceImpl.Rejected r = (OpsReconcileServiceImpl.Rejected) e;
        return "PRECONDITION_FAILED".equals(r.code) && r.failed != null && r.failed.contains(reason);
    }

    private Integer scalarLock(long sku) {
        return jdbc.queryForObject("SELECT IFNULL(lock_stock, 0) FROM pms_sku_stock WHERE id = ?",
                Integer.class, sku);
    }

    // ------------------------------------------------------------------ 判据

    @Test
    @DisplayName("①阳性：漂移行按 Σ在途 回写 ⇒ RECONCILED + updated_rows=1 + 库值逐字等于重算值（⛔ 目标值不由请求体给）")
    void driftedSkuIsRewrittenToRecomputedInflight() {
        seedSku(SKU, 7, 100);
        seedOrderWithItem(1, SKU, 2, 0, 0);
        seedOrderWithItem(2, SKU, 1, 0, 0);
        assertThat(portalOrderDao.selectSkuInflightQuantity(SKU)).as("前置：Σ在途 = 2+1 = 3").isEqualTo(3);
        assertThat(scalarLock(SKU)).as("前置：账面是 7（偏差存在，否则这格恒真）").isEqualTo(7);

        OpsReconcileService.StockLockOutcome out = opsReconcileService.reconcileStockLockLedger(SKU);

        assertThat(out.result).as("结论位").isEqualTo("RECONCILED");
        assertThat(out.outcomeCode).as("outcome_code 与 result 同名（形制同 §B2）").isEqualTo("RECONCILED");
        assertThat(out.skuId).isEqualTo(SKU);
        assertThat(out.lockStockBefore).as("改前现值 = 7（注册表 verifier 的「前后差值可复算」）").isEqualTo(7);
        assertThat(out.inflight).as("重算出的目标值 = 3").isEqualTo(3);
        assertThat(out.updatedRows).as("真回写了一行").isEqualTo(1);
        assertThat(scalarLock(SKU)).as("回读库：lock_stock 已等于 Σ在途").isEqualTo(3);
    }

    @Test
    @DisplayName("②幂等：账面已等于 Σ在途 ⇒ ALREADY_CONSISTENT + updated_rows=0 + 库值不动（重复调用不是第二次副作用）")
    void consistentLedgerIsLeftAlone() {
        seedSku(SKU, 4, 100);
        seedOrderWithItem(3, SKU, 4, 0, 0);

        OpsReconcileService.StockLockOutcome out = opsReconcileService.reconcileStockLockLedger(SKU);

        assertThat(out.result).as("已一致 ⇒ 非异常，但不是「修好了」").isEqualTo("ALREADY_CONSISTENT");
        assertThat(out.updatedRows).as("⛔ 不写").isEqualTo(0);
        assertThat(out.inflight).isEqualTo(4);
        assertThat(scalarLock(SKU)).isEqualTo(4);
        // 阳性对照：同一个夹具里换成真偏差 ⇒ 同一支口必须写（否则 0 行那条腿是恒真的「不写」）
        seedSku(SKU_OTHER, 9, 100);
        seedOrderWithItem(4, SKU_OTHER, 6, 0, 0);
        assertThat(opsReconcileService.reconcileStockLockLedger(SKU_OTHER).result)
                .as("阳性对照：真偏差那一行必须走 RECONCILED").isEqualTo("RECONCILED");
    }

    @Test
    @DisplayName("③口径与只读对账口逐字同源：已付款单(1) 与已软删单 的行量 ⛔ 不计入 Σ在途")
    void inflightCountsOnlyPendingNotDeletedOrders() {
        seedSku(SKU, 99, 100);
        seedOrderWithItem(5, SKU, 2, 0, 0);   // 计入
        seedOrderWithItem(6, SKU, 5, 1, 0);   // 已付款 ⇒ 不计入
        seedOrderWithItem(7, SKU, 3, 0, 1);   // 已软删 ⇒ 不计入

        OpsReconcileService.StockLockOutcome out = opsReconcileService.reconcileStockLockLedger(SKU);

        assertThat(out.inflight).as("Σ在途 只 = 那张「待付款未删除」单的 2 件（⛔ 把已付款/已删除的也算进来 = 口径分叉）")
                .isEqualTo(2);
        assertThat(out.result).isEqualTo("RECONCILED");
        assertThat(scalarLock(SKU)).as("回写后账面 = 2 而不是 2+5+3=10").isEqualTo(2);
    }

    @Test
    @DisplayName("④证据行走服务口 ⇒ 409 EVIDENCE_ROW_PROTECTED 且 -24/-8 逐字在位（含同格内的非证据行阳性对照）")
    void evidenceRowsAreRefusedByTheServiceGuard() {
        // 先在同一次运行里证明「这口真会写非证据行」，否则下面的「没写」可能是「压根没走到」
        seedSku(SKU, 8, 100);
        seedOrderWithItem(8, SKU, 5, 0, 0);
        assertThat(opsReconcileService.reconcileStockLockLedger(SKU).result).isEqualTo("RECONCILED");

        assertThatThrownBy(() -> opsReconcileService.reconcileStockLockLedger(EVIDENCE_SKU_A))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .matches(e -> "EVIDENCE_ROW_PROTECTED".equals(((OpsReconcileServiceImpl.Rejected) e).code));
        assertThatThrownBy(() -> opsReconcileService.reconcileStockLockLedger(EVIDENCE_SKU_B))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .matches(e -> "EVIDENCE_ROW_PROTECTED".equals(((OpsReconcileServiceImpl.Rejected) e).code));
        assertThat(scalarLock(EVIDENCE_SKU_A)).as("AGENTS.md §2：98 的 -24 必须逐字还在").isEqualTo(-24);
        assertThat(scalarLock(EVIDENCE_SKU_B)).as("102 的 -8 同理").isEqualTo(-8);
    }

    @Test
    @DisplayName("⑤SQL 的 WHERE 硬拒独立承重：直调 DAO 绕开服务层预检，对 98 仍 0 行（同句对非证据行 1 行=阳性对照）")
    void sqlGuardRejectsEvidenceRowWithoutServicePrecheck() {
        seedSku(SKU, 7, 100);
        // 🔴 这一发不经 OpsReconcileService ⇒ 唯一能挡住它的就是 SQL 里的 `id NOT IN (98, 102)`。
        //    摘掉那一句的变异刀只有在这里才会红（服务层预检会替它挡住上面那条腿）。
        assertThat(portalOrderDao.casReconcileSkuLockStock(EVIDENCE_SKU_A, 0, -24))
                .as("证据行 98：哪怕 expectCurrent 完全对得上，WHERE 也必须拒").isEqualTo(0);
        assertThat(portalOrderDao.casReconcileSkuLockStock(EVIDENCE_SKU_B, 0, -8))
                .as("证据行 102 同理").isEqualTo(0);
        assertThat(scalarLock(EVIDENCE_SKU_A)).isEqualTo(-24);
        assertThat(scalarLock(EVIDENCE_SKU_B)).isEqualTo(-8);
        // 阳性对照：同一支语句对非证据行、expectCurrent 正确 ⇒ 必须真写 1 行（⛔ 让「WHERE 全拒」冒充安全）
        assertThat(portalOrderDao.casReconcileSkuLockStock(SKU, 3, 7)).as("非证据行 + 正确现值 ⇒ 1 行").isEqualTo(1);
        assertThat(scalarLock(SKU)).as("写进去的就是 3").isEqualTo(3);
    }

    @Test
    @DisplayName("⑥CAS 有牙：expectCurrent 与现值不符 ⇒ 0 行；SKU 不存在 ⇒ 404 SKU_NOT_FOUND（⛔ 不当 0 处理）")
    void casRejectsStaleReadingAndMissingSkuIsNotFound() {
        seedSku(SKU, 7, 100);
        assertThat(portalOrderDao.casReconcileSkuLockStock(SKU, 3, 6))
                .as("现值是 7，拿 6 去 CAS ⇒ 0 行（这就是「读到什么只许从什么改出去」）").isEqualTo(0);
        assertThat(scalarLock(SKU)).as("没被抢改的账面原样在位").isEqualTo(7);
        assertThat(portalOrderDao.selectSkuLockStock(SKU_MISSING))
                .as("行不存在 ⇒ null（⛔ 不能读成 0，那是「锁定量为 0」这个合法账面）").isNull();
        assertThatThrownBy(() -> opsReconcileService.reconcileStockLockLedger(SKU_MISSING))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .matches(e -> "SKU_NOT_FOUND".equals(((OpsReconcileServiceImpl.Rejected) e).code)
                        && ((OpsReconcileServiceImpl.Rejected) e).httpStatus == 404);
        // 错误码分两层（与同族 §B2 响应体一致）：`code` = PRECONDITION_FAILED，具体原因在 `failed` 里
        assertThatThrownBy(() -> opsReconcileService.reconcileStockLockLedger(null))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .matches(e -> isPreconditionFailed(e, "SKU_ID_REQUIRED"));
        assertThatThrownBy(() -> opsReconcileService.reconcileStockLockLedger(0L))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .matches(e -> isPreconditionFailed(e, "SKU_ID_INVALID"));
    }

}
