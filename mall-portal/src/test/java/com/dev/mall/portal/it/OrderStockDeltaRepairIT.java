package com.dev.mall.portal.it;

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
 * 逐单库存偏差修复口的语义测试：{@code OpsReconcileService#repairOrderStockDelta}，即对账动作
 * {@code reconcile_order_stock_delta} 的写入半边（只读复算的半边由 {@code StockDeltaInspectIT} 覆盖）。
 *
 * <p>钉住四件事：
 * <ol>
 *   <li><b>目标值在事务内现算</b>：目标 lock_stock 等于「在途订单行数量之和」，与请求体无关，
 *       且与只读复算接口取同一算法；</li>
 *   <li><b>幂等</b>：已一致时返回 ALREADY_CONSISTENT 且零写入；多行订单「全有或全无」由服务层保证
 *       （任一行更新 0 行则整单拒绝 409），本类夹具以单行订单钉住主路径；</li>
 *   <li><b>证据行零触碰</b>：sku 98/102 是一次历史事故遗留的脏数据（lock_stock=-24/-8），刻意保留作对账证据；
 *       订单引用它们时返回行 {@code protected_evidence_row=true}，两行的 lock_stock 逐字不动；</li>
 *   <li><b>入参形状</b>：缺参/非法返回 409，订单不存在返回 404；零行不许读成「已一致」。</li>
 * </ol>
 *
 * <p>夹具只新增行（sku id 在 990_00x 段、订单 id 自 990_300 起），不改证据行 98/102（只读校验其绝对值）。
 * 未覆盖：{@code POST /internal/ops/reconcile/order-stock-delta} 的运行时入口校验读数（缺内部令牌 401 /
 * 功能开关关闭 404），由挂在 {@link InternalOpsReconcileController} 下的既有集成测试断言；
 * 网关侧执行器/验证器（{@code OpsRepairGateway}/{@code OpsRepairVerifier}）由 admin 模块的测试覆盖。
 */
@Tag("integration")
@ActiveProfiles("it")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-m116c-placeholder-not-a-secret",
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
class OrderStockDeltaRepairIT {

    /** 夹具专用号段：避开证据行 98/102，也不与种子数据中的任何一行重叠。 */
    private static final long SKU = 990_003L;
    private static final long SKU_B = 990_004L;
    private static final long ORDER_BASE = 990_300L;
    private static final long EVIDENCE_SKU_A = 98L;
    private static final long EVIDENCE_SKU_B = 102L;
    private static final String TEST_ONLY_JWT_SECRET = "it-m116c-transient-" + UUID.randomUUID();

    @Autowired
    private OpsReconcileService opsReconcileService;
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

    /** 前置自证：本类不执行任何 DDL；两枚证据行必须原样在位（否则后续用例没有校验对象）。 */
    @BeforeAll
    void assertEvidenceRowsAreInSitu() {
        assertThat(scalarLock(EVIDENCE_SKU_A)).as("夹具库里证据行 98 的 -24 在位").isEqualTo(-24);
        assertThat(scalarLock(EVIDENCE_SKU_B)).as("阳性对照：102 的 -8 也在位").isEqualTo(-8);
    }

    @AfterEach
    void cleanFixtures() {
        jdbc.update("DELETE FROM oms_order_item WHERE order_id >= ? AND order_id < ?", ORDER_BASE, ORDER_BASE + 100);
        jdbc.update("DELETE FROM oms_order WHERE id >= ? AND id < ?", ORDER_BASE, ORDER_BASE + 100);
        jdbc.update("DELETE FROM pms_sku_stock WHERE id IN (?, ?)", SKU, SKU_B);
    }

    // ------------------------------------------------------------------ 夹具

    private void seedSku(long id, int lockStock, int stock) {
        jdbc.update("INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock)"
                        + " VALUES (?, 27, ?, 99.00, ?, ?)",
                id, "IT-M116C-" + id, stock, lockStock);
    }

    /** 造一张订单 + 一条指向指定 SKU 的行；status/deleteStatus 由用例给。 */
    private void seedOrderWithItem(long orderSeq, long sku, int qty, int status, int deleteStatus) {
        long orderId = ORDER_BASE + orderSeq;
        long orderSn = 990_300_000L + orderSeq;
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                        + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name,"
                        + " receiver_phone, integration, growth)"
                        + " VALUES (?, 990300, ?, NOW() - INTERVAL 1 HOUR, ?, 2, 0, 1, ?, ?, 0, ?, 'IT-M116C',"
                        + " '19900000004', 0, 0)",
                orderId, orderSn, status, new BigDecimal(qty * 99), new BigDecimal(qty * 99), deleteStatus);
        jdbc.update("INSERT INTO oms_order_item (order_id, order_sn, product_id, product_sku_id, product_quantity,"
                        + " product_name, product_price, product_sku_code)"
                        + " VALUES (?, ?, 27, ?, ?, 'IT-M116C 商品', 99.00, ?)",
                orderId, orderSn, sku, qty, "IT-M116C-" + sku);
        if (status == 1) {
            jdbc.update("UPDATE oms_order SET payment_time = NOW() WHERE id = ?", orderId);
        }
    }

    private static boolean isRejected(Throwable e, int httpStatus, String code, String reason) {
        if (!(e instanceof OpsReconcileServiceImpl.Rejected)) {
            return false;
        }
        OpsReconcileServiceImpl.Rejected r = (OpsReconcileServiceImpl.Rejected) e;
        return r.httpStatus == httpStatus && code.equals(r.code)
                && (reason == null || (r.failed != null && r.failed.contains(reason)));
    }

    private Integer scalarLock(long sku) {
        return jdbc.queryForObject("SELECT IFNULL(lock_stock, 0) FROM pms_sku_stock WHERE id = ?",
                Integer.class, sku);
    }

    // ------------------------------------------------------------------ 用例

    @Test
    @DisplayName("①阳性：单带偏差（lock 抬高）⇒ RECONCILED + lock 回 Σ在途；再跑 ⇒ ALREADY_CONSISTENT（幂等）")
    void driftedOrderIsRepairedThenIdempotent() {
        seedSku(SKU, 2, 100);
        seedSku(SKU_B, 2, 100);
        seedOrderWithItem(1, SKU, 2, 0, 0);    // 未付款 ⇒ 占锁 2
        seedOrderWithItem(2, SKU_B, 1, 0, 0);  // 未付款 ⇒ 占锁 1
        // 造偏差：只把 SKU_B 的账面抬高（模拟「取消后锁未释放」的残留——账面比在途订单行数量之和多）
        jdbc.update("UPDATE pms_sku_stock SET lock_stock = 9 WHERE id = ?", SKU_B);
        assertThat(scalarLock(SKU)).as("前置：SKU 本已一致").isEqualTo(2);
        assertThat(scalarLock(SKU_B)).as("前置：SKU_B 偏差存在（9 vs Σ在途 1）").isEqualTo(9);

        OpsReconcileService.StockDeltaRepairOutcome out = opsReconcileService.repairOrderStockDelta(ORDER_BASE + 2);

        assertThat(out.result).as("结论位").isEqualTo("RECONCILED");
        assertThat(out.outcomeCode).isEqualTo("RECONCILED");
        assertThat(out.orderId).isEqualTo(ORDER_BASE + 2);
        assertThat(out.orderStatus).as("订单终态/状态 ⛔ 被顺手动").isEqualTo(0);
        assertThat(out.updatedRows).as("只回写偏差那一行").isEqualTo(1);
        OpsReconcileService.StockDeltaRepairRow skuRow = out.rows.stream()
                .filter(r -> r.skuId == SKU_B).findFirst().orElseThrow();
        assertThat(skuRow.lockStockBefore).as("CAS 现值 = 9（前后差值可复算）").isEqualTo(9);
        assertThat(skuRow.target).as("目标 = 事务内现算 Σ在途 = 1").isEqualTo(1);
        assertThat(skuRow.updatedRows).isEqualTo(1);
        assertThat(scalarLock(SKU_B)).as("回读库：lock_stock 已等于 Σ在途").isEqualTo(1);
        assertThat(scalarLock(SKU)).as("同单里本已一致的 sku ⛔ 被顺手重写").isEqualTo(2);

        // 幂等：第二次调用零写入
        OpsReconcileService.StockDeltaRepairOutcome again =
                opsReconcileService.repairOrderStockDelta(ORDER_BASE + 2);
        assertThat(again.result).isEqualTo("ALREADY_CONSISTENT");
        assertThat(again.updatedRows).as("⛔ 不写").isEqualTo(0);
        assertThat(scalarLock(SKU_B)).isEqualTo(1);
    }

    @Test
    @DisplayName("②口径同源：已付款单(1) 的行量不计入 Σ在途 ⇒ 其残留锁被修到 0 贡献；已软删同形状")
    void paidOrderResidueIsRepairedToZeroContribution() {
        seedSku(SKU, 5, 100);
        seedOrderWithItem(3, SKU, 3, 1, 0);   // 已付款：不该占锁，但账面残留 5
        assertThat(scalarLock(SKU)).as("前置：已付款单的锁残留 = 5").isEqualTo(5);

        OpsReconcileService.StockDeltaRepairOutcome out = opsReconcileService.repairOrderStockDelta(ORDER_BASE + 3);

        assertThat(out.result).isEqualTo("RECONCILED");
        assertThat(out.orderStatus).as("订单状态 ⛔ 被顺手动").isEqualTo(1);
        assertThat(out.updatedRows).isEqualTo(1);
        assertThat(scalarLock(SKU)).as("已付款单贡献 0 ⇒ lock_stock 回 Σ在途 = 0").isEqualTo(0);

        // 已软删订单同形状：行量同样不计入在途
        seedOrderWithItem(4, SKU, 2, 0, 1);   // 软删单：行量不计入
        OpsReconcileService.StockDeltaRepairOutcome out2 = opsReconcileService.repairOrderStockDelta(ORDER_BASE + 4);
        assertThat(out2.result).as("软删单贡献 0 ⇒ 无偏差可修").isEqualTo("ALREADY_CONSISTENT");
        assertThat(scalarLock(SKU)).isEqualTo(0);
    }

    @Test
    @DisplayName("③证据行零触碰：订单引用 sku 98 ⇒ 返回行 protected_evidence_row=true、98/102 逐字不动、整体不报 RECONCILED")
    void evidenceRowsAreNeverTouched() {
        seedSku(SKU, 1, 100);
        seedOrderWithItem(5, EVIDENCE_SKU_A, 4, 0, 0);  // 引用证据行 98（98 行本身在种子里，非夹具建）
        seedOrderWithItem(6, SKU, 1, 0, 0);             // 同单再挂一枚自己的 sku（本已一致）

        OpsReconcileService.StockDeltaRepairOutcome out = opsReconcileService.repairOrderStockDelta(ORDER_BASE + 5);

        OpsReconcileService.StockDeltaRepairRow evRow = out.rows.stream()
                .filter(r -> r.skuId == EVIDENCE_SKU_A).findFirst().orElseThrow();
        assertThat(evRow.protectedEvidenceRow).as("98 被标记为证据行").isTrue();
        assertThat(evRow.updatedRows).as("⛔ 零写入").isEqualTo(0);
        assertThat(out.result).as("证据行不出结论 ⇒ 无偏差行 ⇒ 不报 RECONCILED").isEqualTo("ALREADY_CONSISTENT");
        assertThat(out.updatedRows).isEqualTo(0);
        assertThat(scalarLock(EVIDENCE_SKU_A)).as("98 的 -24 逐字未动").isEqualTo(-24);
        assertThat(scalarLock(EVIDENCE_SKU_B)).as("102 的 -8 逐字未动").isEqualTo(-8);
    }

    @Test
    @DisplayName("④入参形状：缺参/非法 ⇒ 409 PRECONDITION_FAILED；订单不存在 ⇒ 404 ORDER_NOT_FOUND（⛔ 零行≠一致）")
    void inputShapeAndOrderNotFound() {
        assertThatThrownBy(() -> opsReconcileService.repairOrderStockDelta(null))
                .as("缺 order_id").isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(isRejected(e, 409, "PRECONDITION_FAILED", "ORDER_ID_REQUIRED")).isTrue());
        assertThatThrownBy(() -> opsReconcileService.repairOrderStockDelta(0L))
                .as("order_id < 1").isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(isRejected(e, 409, "PRECONDITION_FAILED", "ORDER_ID_INVALID")).isTrue());
        assertThatThrownBy(() -> opsReconcileService.repairOrderStockDelta(ORDER_BASE + 99))
                .as("订单不存在 ⇒ 404，⛔ 不许读成「已一致」").isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(isRejected(e, 404, "ORDER_NOT_FOUND", null)).isTrue());
    }

    @Test
    @DisplayName("⑤NO_STOCK_ROWS：订单存在但无商品行 ⇒ 结果位 NO_STOCK_ROWS、零行（不是 404 也不是一致）")
    void orderWithoutStockRowsIsNotAnError() {
        long orderId = ORDER_BASE + 7;
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                        + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name,"
                        + " receiver_phone, integration, growth)"
                        + " VALUES (?, 990300, ?, NOW() - INTERVAL 1 HOUR, 0, 2, 0, 1, 0, 0, 0, 0, 'IT-M116C',"
                        + " '19900000004', 0, 0)",
                orderId, 990_300_007L);

        OpsReconcileService.StockDeltaRepairOutcome out = opsReconcileService.repairOrderStockDelta(orderId);

        assertThat(out.result).as("没有商品行 ⇒ 没有可修的东西（⛔ 不是 404：订单在）").isEqualTo("NO_STOCK_ROWS");
        assertThat(out.updatedRows).isEqualTo(0);
        assertThat(out.rows).isEmpty();
    }
}
