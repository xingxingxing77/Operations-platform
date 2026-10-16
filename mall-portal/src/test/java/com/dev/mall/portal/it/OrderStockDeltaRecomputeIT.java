package com.dev.mall.portal.it;

import com.dev.mall.portal.service.OpsReconcileService;
import com.dev.mall.portal.service.impl.OpsReconcileServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MO-D104-3b 判据：**逐单库存偏差复算口**（L2 动作 {@code reconcile_order_stock_delta} 的复算半）。
 *
 * <p>流程件那一行要的读数就两句：<b>复算值与逐单账面可复现</b>、<b>证据行硬跳过</b>。
 * 本类九格各自钉住其中一半：①②③④⑦⑨ 钉「算得出来、且算得跟账面一致」，⑤ 钉证据行，⑥ 钉「只读 + 可复现」，⑧ 钉入参形状。
 *
 * <p>🔴 与 D104-1（MO-M11-6b）那枚写口的分工：那一批按 <b>sku</b> 重算 Σ在途 并 CAS 回写；
 * 本批按 <b>order</b> 归因「这单对该 sku 的锁定账该占多少」，⛔ 一行都不写
 * —— 注册表要的写口带的是 {@code stock>=n AND lock_stock>=n} 双守卫（支付实扣那侧），那半件仍属 {@code needs_api}。
 *
 * <p>⚠️ 交账口径：判据走 <b>service 直调 + 真 MySQL</b>（Testcontainers 自起），<b>没有 HTTP 档</b>
 * —— 与 2a/2b/2c 同一族欠账（本线 🟡 第 ⑧ 格），⛔ 别把它读成「端点与门控已实测」。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-d104-3b-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
})
class OrderStockDeltaRecomputeIT {

    /** 专属号段：订单 997_001、SKU 997_101/997_102、行 997_301/997_302（⛔ 不碰种子行、⛔ 不碰 98/102 的账面） */
    private static final long ORDER_ID = 997_001L;
    private static final long SKU = 997_101L;
    private static final long MEMBER_ID = 995_804L;
    private static final String ORDER_SN = "IT-3B-997001";
    /** AGENTS.md §2 的一手证据行：{@code lock_stock=-24}，本批只读它、⛔ 任何动作都不许写它 */
    private static final long EVIDENCE_SKU = 98L;

    @Autowired
    private OpsReconcileService opsReconcileService;
    @Autowired
    private JdbcTemplate jdbc;

    /** 注解里不能拼运行期值（Java「表达式不允许用作注释值」），与 11-3 同法走动态属性 */
    private static final String TEST_ONLY_JWT_SECRET = "it-d104-3b-" + UUID.randomUUID();

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.start();
        registry.add("sa-token.jwt-secret-key", () -> TEST_ONLY_JWT_SECRET);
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
    }

    /** 造一单：指定订单状态/软删位 + 本单占该 SKU 的量 + 该 SKU 账面 lock_stock 现值。 */
    private void seed(int orderStatus, int deleteStatus, int itemQty, int lockStock) {
        clear();
        jdbc.update("INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock)"
                + " VALUES (?, ?, ?, 10.00, 100, ?)", SKU, 997_201L, "IT-3B-SKU", lockStock);
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone)"
                + " VALUES (?, ?, ?, NOW() - INTERVAL 1 DAY, ?, 2, 0, 1, 30.00, 30.00, 0, ?, 'IT-3B', '19900000011')",
                ORDER_ID, MEMBER_ID, ORDER_SN, orderStatus, deleteStatus);
        jdbc.update("INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_price,"
                + " product_quantity, real_amount, product_sku_id, product_sku_code)"
                + " VALUES (997301, ?, ?, 997201, 'IT-3B 商品', 10.00, ?, 30.00, ?, 'IT-3B-SKU')",
                ORDER_ID, ORDER_SN, itemQty, SKU);
    }

    /** 证据行那一单：本单的商品行直接指向 sku 98（账面仍是 -24，本批不改它） */
    private void seedEvidenceOrder() {
        clear();
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone)"
                + " VALUES (?, ?, ?, NOW() - INTERVAL 1 DAY, 0, 2, 0, 1, 10.00, 10.00, 0, 0, 'IT-3B', '19900000011')",
                ORDER_ID, MEMBER_ID, ORDER_SN);
        jdbc.update("INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_price,"
                + " product_quantity, real_amount, product_sku_id, product_sku_code)"
                + " VALUES (997302, ?, ?, 997201, 'IT-3B 证据行商品', 10.00, 1, 10.00, ?, 'IT-3B-EVD')",
                ORDER_ID, ORDER_SN, EVIDENCE_SKU);
    }

    private void clear() {
        jdbc.update("DELETE FROM oms_order_item WHERE order_id = ?", ORDER_ID);
        jdbc.update("DELETE FROM oms_order WHERE id = ?", ORDER_ID);
        jdbc.update("DELETE FROM pms_sku_stock WHERE id IN (?, 997102)", SKU);
    }

    private OpsReconcileService.StockDeltaOutcome recompute() {
        return opsReconcileService.inspectOrderStockDelta(ORDER_ID);
    }

    private OpsReconcileService.StockDeltaRow row(OpsReconcileService.StockDeltaOutcome out, long skuId) {
        return out.rows.stream().filter(r -> Long.valueOf(skuId).equals(r.skuId)).findFirst().orElseThrow(
                () -> new AssertionError("复算结果里没有 sku " + skuId + "，实际 rows=" + out.rows));
    }

    private Map<String, Object> skuBook() {
        return jdbc.queryForMap("SELECT stock, lock_stock FROM pms_sku_stock WHERE id = ?", SKU);
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("① 阳性对照：未付款单占 3 件、账面 lock_stock=3 ⇒ 该单贡献 3、Σ在途 3、偏差 0、CONSISTENT（缺这一半，下面所有「报偏差」都可能是复算口本身坏了）")
    void consistentPendingOrderIsReproduced() {
        seed(0, 0, 3, 3);

        OpsReconcileService.StockDeltaOutcome out = recompute();
        OpsReconcileService.StockDeltaRow r = row(out, SKU);

        assertThat(out.result).isEqualTo("CONSISTENT");
        assertThat(out.orderStatus).isEqualTo(0);
        assertThat(r.quantity).isEqualTo(3);
        assertThat(r.expectedLockContribution).as("未付款未软删的单该占 3").isEqualTo(3);
        assertThat(r.inflight).isEqualTo(3);
        assertThat(r.lockStock).isEqualTo(3);
        assertThat(r.lockDelta).isEqualTo(0);
        assertThat(r.protectedEvidenceRow).isFalse();
    }

    @Test
    @DisplayName("② 已付款单（status=1）该贡献 0；账面还压着 3 ⇒ 复算口必须报 DEVIATION_FOUND（= 「实扣没释放」那类账实分离）")
    void paidOrderContributesNothingButStaleLockIsDeviation() {
        seed(1, 0, 3, 3);

        OpsReconcileService.StockDeltaOutcome out = recompute();
        OpsReconcileService.StockDeltaRow r = row(out, SKU);

        assertThat(r.expectedLockContribution).as("已付款的单不该再占锁定账").isEqualTo(0);
        assertThat(r.inflight).isEqualTo(0);
        assertThat(r.lockDelta).isEqualTo(-3);
        assertThat(out.result).isEqualTo("DEVIATION_FOUND");
    }

    @Test
    @DisplayName("③ 已关闭单（status=4）该贡献 0（取消释放之后账面归零 ⇒ CONSISTENT，证明「贡献 0」不是因为整条链路恒 0）")
    void closedOrderContributesNothing() {
        seed(4, 0, 3, 0);

        OpsReconcileService.StockDeltaOutcome out = recompute();
        OpsReconcileService.StockDeltaRow r = row(out, SKU);

        assertThat(r.expectedLockContribution).isEqualTo(0);
        assertThat(r.lockDelta).isEqualTo(0);
        assertThat(out.result).as("释放干净了的关闭单不许被报成偏差").isEqualTo("CONSISTENT");
    }

    @Test
    @DisplayName("④ 软删单（status=0 但 delete_status=1）该贡献 0 —— Σ在途 与「本单贡献」两处都得排除它，⛔ 只排一半")
    void softDeletedPendingOrderContributesNothing() {
        seed(0, 1, 3, 0);

        OpsReconcileService.StockDeltaOutcome out = recompute();
        OpsReconcileService.StockDeltaRow r = row(out, SKU);

        assertThat(out.orderDeleteStatus).isEqualTo(1);
        assertThat(r.expectedLockContribution).as("软删单不占锁定账").isEqualTo(0);
        assertThat(r.inflight).as("Σ在途 里也不许有它（否则贡献 0 而 Σ在途 3 = 自相矛盾）").isEqualTo(0);
        assertThat(out.result).isEqualTo("CONSISTENT");
    }

    @Test
    @DisplayName("⑤ 证据行 sku 98：标 protected、偏差出 null（⛔ 不是 0、⛔ 不是 -24 那个数），且本口一行都没写它")
    void evidenceRowIsSkippedNotRecomputed() {
        seedEvidenceOrder();
        String lockBefore = String.valueOf(jdbc.queryForObject(
                "SELECT lock_stock FROM pms_sku_stock WHERE id = ?", Integer.class, EVIDENCE_SKU));

        OpsReconcileService.StockDeltaOutcome out = recompute();
        OpsReconcileService.StockDeltaRow r = row(out, EVIDENCE_SKU);

        assertThat(r.protectedEvidenceRow).isTrue();
        assertThat(r.lockDelta).as("证据行只许「本口不出结论」，报 0 会被读成账面已核对过").isNull();
        assertThat(out.result).as("证据行不参与偏差判定").isEqualTo("CONSISTENT");
        String lockAfter = String.valueOf(jdbc.queryForObject(
                "SELECT lock_stock FROM pms_sku_stock WHERE id = ?", Integer.class, EVIDENCE_SKU));
        assertThat(lockAfter).as("跑完复算，98 的账面必须逐字不变").isEqualTo(lockBefore);
    }

    @Test
    @DisplayName("⑥ 只读 + 可复现：连调两次逐字段相等，且 pms_sku_stock / oms_order 前后逐字未动")
    void recomputeIsReadOnlyAndReproducible() {
        seed(0, 0, 3, 9);
        Map<String, Object> bookBefore = skuBook();
        Map<String, Object> orderBefore = jdbc.queryForMap(
                "SELECT status, delete_status, modify_time IS NULL AS never_modified FROM oms_order WHERE id = ?", ORDER_ID);

        OpsReconcileService.StockDeltaOutcome first = recompute();
        OpsReconcileService.StockDeltaOutcome second = recompute();

        assertThat(second.result).isEqualTo(first.result);
        assertThat(second.orderStatus).isEqualTo(first.orderStatus);
        assertThat(second.rows).hasSize(first.rows.size());
        assertThat(row(second, SKU).lockDelta).isEqualTo(row(first, SKU).lockDelta);
        assertThat(row(second, SKU).inflight).isEqualTo(row(first, SKU).inflight);
        assertThat(skuBook()).isEqualTo(bookBefore);
        assertThat(jdbc.queryForMap("SELECT status, delete_status, modify_time IS NULL AS never_modified"
                + " FROM oms_order WHERE id = ?", ORDER_ID)).isEqualTo(orderBefore);
    }

    @Test
    @DisplayName("⑦ 真偏差要报得出来：账面 5 而 Σ在途 3 ⇒ delta=-2、DEVIATION_FOUND（⛔ 不许把偏差算成 0 蒙过去）")
    void realDeviationIsSurfaced() {
        seed(0, 0, 3, 5);

        OpsReconcileService.StockDeltaOutcome out = recompute();
        OpsReconcileService.StockDeltaRow r = row(out, SKU);

        assertThat(r.inflight).isEqualTo(3);
        assertThat(r.lockStock).isEqualTo(5);
        assertThat(r.lockDelta).isEqualTo(-2);
        assertThat(out.result).isEqualTo("DEVIATION_FOUND");
    }

    @Test
    @DisplayName("⑧ 入参形状：null ⇒ 409 ORDER_ID_REQUIRED；<1 ⇒ 409 ORDER_ID_INVALID；不存在的单 ⇒ 404 ORDER_NOT_FOUND（⛔ 零行不许读成 CONSISTENT）")
    void missingOrUnknownOrderIsRejected() {
        assertThatThrownBy(() -> opsReconcileService.inspectOrderStockDelta(null))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(((OpsReconcileServiceImpl.Rejected) e).failed).contains("ORDER_ID_REQUIRED"));
        assertThatThrownBy(() -> opsReconcileService.inspectOrderStockDelta(0L))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(((OpsReconcileServiceImpl.Rejected) e).failed).contains("ORDER_ID_INVALID"));
        clear();
        assertThatThrownBy(() -> opsReconcileService.inspectOrderStockDelta(ORDER_ID))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> {
                    OpsReconcileServiceImpl.Rejected r = (OpsReconcileServiceImpl.Rejected) e;
                    assertThat(r.httpStatus).isEqualTo(404);
                    assertThat(r.failed).contains("ORDER_NOT_FOUND");
                });
    }

    @Test
    @DisplayName("⑨ 同单两行同 SKU ⇒ 合并成一行、quantity 相加（⛔ 别把「该单占多少」算成两行各一份，那会虚增贡献）")
    void duplicateSkuLinesAreMerged() {
        seed(0, 0, 3, 6);
        jdbc.update("INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_price,"
                + " product_quantity, real_amount, product_sku_id, product_sku_code)"
                + " VALUES (997303, ?, ?, 997201, 'IT-3B 商品第二行', 10.00, 3, 30.00, ?, 'IT-3B-SKU')",
                ORDER_ID, ORDER_SN, SKU);

        OpsReconcileService.StockDeltaOutcome out = recompute();

        List<OpsReconcileService.StockDeltaRow> forSku =
                out.rows.stream().filter(x -> Long.valueOf(SKU).equals(x.skuId)).toList();
        assertThat(forSku).as("一个 sku 只能出一行").hasSize(1);
        assertThat(forSku.get(0).quantity).isEqualTo(6);
        assertThat(forSku.get(0).expectedLockContribution).isEqualTo(6);
        assertThat(forSku.get(0).lockDelta).isEqualTo(0);
        assertThat(out.result).isEqualTo("CONSISTENT");
    }
}
