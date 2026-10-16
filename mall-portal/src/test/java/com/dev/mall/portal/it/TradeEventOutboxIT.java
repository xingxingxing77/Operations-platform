package com.dev.mall.portal.it;

import com.dev.mall.portal.component.TradeEventRecorder;
import com.dev.mall.portal.constant.TradeEventType;
import com.dev.mall.portal.service.AlipayService;
import com.dev.mall.portal.service.OmsPortalOrderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MO-D104-7b 支付域事件台账（兼事务性 Outbox）的落库判据，逐条对着细化稿 §5 的 T1~T5 打。
 *
 * <p>🔴 <strong>夹具取档</strong>：本表<b>刻意没挂进</b> {@link MallMysqlContainer#SCHEMA_SCRIPTS} ——
 * 那张清单一旦被加表，会连带三枚 M1 期的判据变红（{@code OpsSchemaGuardIT:76} 拿
 * {@code GROUP_CONCAT(... LIKE 'ops\_%')} 逐字钉「03 §3.1-3.9 的<b>九表</b>清单」）。
 * ⇒ 本类照 {@code OpsReconcileIT:106} 的先例，<b>自己灌</b> {@code upgrade-trade-event-ledger.sql}
 * （脚本是 {@code CREATE TABLE IF NOT EXISTS}，幂等；共享夹具的 90 张表与那条「九表」断言一行不动）。
 * 代价与翻案口径记在 {@code docs/database/schema-changes.md} 的 MO-D104-7b 一节。
 *
 * <p>🔴 开关：本类用 {@code mall.trade-event.enabled=true} 起舱（细化稿 D6「dev/IT 显式开」），
 * T1 的关档对照靠 {@link #t1_disabledSwitchKeepsMainFlowByteIdentical()} 里反射翻 bean 那一段。
 *
 * <p>号段 99.6 万，且 <b>⛔ 不许在 {@code oms_order}/{@code pms_sku_stock} 里留 {@code id >= 980000} 的残留</b>
 * —— {@code SeckillGuardIT} 与 {@code PaymentCallbackIT} 的收尾守卫是号段级全局断言。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-trans-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "mall.trade-event.enabled=true",
})
@DisplayName("MO-D104-7b ops_trade_event 同事务入账 / 幂等 / 四源 / 被拒落账（T1~T5）")
class TradeEventOutboxIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();
    private static final String LEDGER_SCRIPT = "upgrade-trade-event-ledger.sql";

    private static final long PRODUCT_ID = 996_001L;
    private static final long MEMBER_ID = 996_301L;
    private static final int QTY = 2;

    /** T2 撑爆列用：`source` 是 VARCHAR(32)，40 字符在 STRICT_TRANS_TABLES 下必报 1406 */
    private static final String OVERLONG_SOURCE = "x".repeat(40);

    // 每一格一对（SKU/订单），互不干扰，读数才能归因到自己那一发
    private static final long SKU_T2_FAIL = 996_002L;
    private static final long ORDER_T2_FAIL = 996_102L;
    private static final long SKU_T2_OK = 996_003L;
    private static final long ORDER_T2_OK = 996_103L;
    private static final long SKU_T3 = 996_004L;
    private static final long ORDER_T3 = 996_104L;
    private static final long SKU_T4_A = 996_005L;
    private static final long ORDER_T4_A = 996_105L;
    private static final long SKU_T4_B = 996_006L;
    private static final long ORDER_T4_B = 996_106L;
    private static final long SKU_T4_C = 996_007L;
    private static final long ORDER_T4_C = 996_107L;
    private static final long SKU_T1 = 996_008L;
    private static final long ORDER_T1 = 996_108L;

    @Autowired
    private OmsPortalOrderService portalOrderService;
    @Autowired
    private AlipayService alipayService;
    @Autowired
    private TradeEventRecorder recorder;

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

    /** 自灌脚本；表数只在本类自己的读数里数，⛔ 不动共享夹具的 90 与「九表」断言 */
    @BeforeAll
    static void loadLedgerTable() throws Exception {
        MallMysqlContainer.ensureSchemaLoaded();
        try (java.sql.Connection c = MallMysqlContainer.connect(); Statement s = c.createStatement()) {
            s.execute(MallMysqlContainer.readSql(LEDGER_SCRIPT));
            while (s.getMoreResults() || s.getUpdateCount() != -1) {
                // 排空多结果集（与共享夹具同一条处理）
            }
        }
        assertThat(scalar("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()"
                + " AND table_name = 'ops_trade_event'"))
                .as("脚本灌完，表必须在位（红在这里 = 夹具缺件，不是产品病）").isEqualTo(1L);
    }

    @AfterEach
    void restoreSwitchAndClean() {
        setSwitch(true);
        MallMysqlContainer.update(
                // 本表在全仓只有这一条写路径，且只有本类的舱把开关打开 ⇒ 整表清空，⛔ 不按号段筛（漏一行就污染下一格）
                "DELETE FROM ops_trade_event",
                "DELETE FROM oms_order_item WHERE order_id IN (" + idsCsv() + ")",
                "DELETE FROM oms_order WHERE id IN (" + idsCsv() + ")",
                "DELETE FROM pms_sku_stock WHERE id IN (" + skuIdsCsv() + ")",
                "DELETE FROM pms_product WHERE id = " + PRODUCT_ID,
                "DELETE FROM ums_member WHERE id = " + MEMBER_ID);
        // 🔴 这两格必须走 scalarString：`scalarLong` 对「空集那一枚 NULL」回的是 0L ⇒ isNull() 恒假
        //    （本仓 §6-1「反证类断言要配阳性对照」的同族形状：这里连对照都不需要，取错类型就永远红）。
        assertThat(scalarString("SELECT GROUP_CONCAT(id) FROM oms_order WHERE id >= 980000"))
                .as("本类不得在 98 万段以上留订单残留").isNull();
        assertThat(scalarString("SELECT GROUP_CONCAT(id) FROM pms_sku_stock WHERE id >= 980000"))
                .as("本类不得在 98 万段以上留 SKU 残留").isNull();
    }

    @BeforeEach
    void fixture() {
        restoreSwitchAndClean();
        MallMysqlContainer.update(
                "INSERT INTO pms_product (id, name, product_sn, price, stock, delete_status, publish_status, sub_title)"
                        + " VALUES (" + PRODUCT_ID + ", 'IT-trade-event', 'IT-SN-996001', 99.00, 50, 0, 1, 'it fixture')");
        insertUnpaidOrder(ORDER_T2_FAIL, SKU_T2_FAIL, 50, QTY);
        insertUnpaidOrder(ORDER_T2_OK, SKU_T2_OK, 50, QTY);
        insertUnpaidOrder(ORDER_T3, SKU_T3, 50, QTY);
        insertUnpaidOrder(ORDER_T4_A, SKU_T4_A, 50, QTY);
        insertUnpaidOrder(ORDER_T4_B, SKU_T4_B, 50, QTY);
        insertUnpaidOrder(ORDER_T4_C, SKU_T4_C, 50, QTY);
        insertUnpaidOrder(ORDER_T1, SKU_T1, 50, QTY);
    }

    // ---------------------------------------------------------------- 判据

    @Test
    @DisplayName("T2 同事务原子性：台账写失败 ⇒ 状态 CAS 一起退回 0、台账零半写行（阳性对照 = 同一条入口正常档）")
    void t2_eventWriteFailureRollsBackOrderStatus() {
        long stockBefore = skuLong(SKU_T2_FAIL, "stock");
        long lockBefore = skuLong(SKU_T2_FAIL, "lock_stock");

        assertThatThrownBy(() -> portalOrderService.paySuccess(ORDER_T2_FAIL, 1, OVERLONG_SOURCE))
                .as("source 撑爆 VARCHAR(32) ⇒ STRICT_TRANS_TABLES 必须把这发抛出来")
                .isInstanceOf(Throwable.class);

        assertThat(orderStatus(ORDER_T2_FAIL)).as("台账写失败 ⇒ 状态必须退回待付款").isEqualTo(0L);
        assertThat(skuLong(SKU_T2_FAIL, "stock")).as("库存没动").isEqualTo(stockBefore);
        assertThat(skuLong(SKU_T2_FAIL, "lock_stock")).as("锁定量没动").isEqualTo(lockBefore);
        assertThat(scalar("SELECT COUNT(*) FROM ops_trade_event WHERE order_id = " + ORDER_T2_FAIL))
                .as("台账不许留半写行").isEqualTo(0L);

        // 阳性对照：同一条入口、合法来源 ⇒ 三处副作用真发生 + 台账恰 1 行（缺它，上面四个「没变」可能只是没走到）
        portalOrderService.paySuccess(ORDER_T2_OK, 1, TradeEventRecorder.SOURCE_DEV_OPS);
        assertThat(orderStatus(ORDER_T2_OK)).as("正常档：状态真被推到已支付").isEqualTo(1L);
        assertThat(skuLong(SKU_T2_OK, "stock")).as("正常档：库存真扣了").isEqualTo(50L - QTY);
        assertThat(skuLong(SKU_T2_OK, "lock_stock")).as("正常档：锁定量真释放了").isEqualTo(QTY - QTY);
        assertThat(scalar("SELECT COUNT(*) FROM ops_trade_event WHERE order_id = " + ORDER_T2_OK))
                .as("正常档：台账恰一行").isEqualTo(1L);
    }

    @Test
    @DisplayName("T3 幂等：同单重复入账 ⇒ order.paid 恰 1 行 + 第二发 CAS 0 行；换键才有第二行（唯一键真承重）")
    void t3_duplicatePaidEntryWritesOneLedgerRow() {
        assertThat(portalOrderService.paySuccess(ORDER_T3, 1, TradeEventRecorder.SOURCE_DEV_OPS))
                .as("第一发要真扣到明细行（一条 SKU 行 = 1，⛔ 不是件数）").isEqualTo(1L);
        assertThat(portalOrderService.paySuccess(ORDER_T3, 1, TradeEventRecorder.SOURCE_DEV_OPS))
                .as("第二发闸门要拿 0 行（这才是「重复回调不重扣」的那道闸）").isEqualTo(0L);

        assertThat(eventCount(TradeEventType.ORDER_PAID, ORDER_T3))
                .as("同一单重复入账 ⇒ 台账恰一行").isEqualTo(1L);

        // 🔴 T3b：连写两发**同键**（绕开 CAS 闸门、直接打写口）⇒ 仍恰 1 行且不抛。
        //   这一格才真正承重 XML 里那句 `ON DUPLICATE KEY UPDATE id = id`：摘掉它，第二发抛 1062，本格当场红。
        //   ⛔ 别因为「上面已经数过 1 行」就省 —— 那一行走的是 CAS 挡回，这一行走的是唯一键，两条路径各自的牙。
        recorder.recordPaid(ORDER_T3, "IT-PS-" + ORDER_T3, TradeEventRecorder.SOURCE_DEV_OPS, 1, 1);
        recorder.recordPaid(ORDER_T3, "IT-PS-" + ORDER_T3, TradeEventRecorder.SOURCE_DEV_OPS, 1, 1);
        assertThat(eventCount(TradeEventType.ORDER_PAID, ORDER_T3))
                .as("同键连打两发 ⇒ 唯一键吃掉重复，行数不动").isEqualTo(1L);

        // 🔴 阳性对照：把同一单换个 idempotency_key 手工写第二行 ⇒ 必须落得下。
        //   缺这一格，「恰一行」可能来自恒不写入而不是唯一键 —— 变异 M2（摘唯一键）就是打在这一格上。
        MallMysqlContainer.update("INSERT INTO ops_trade_event (event_type, source, order_id, order_sn,"
                + " schema_version, payload, idempotency_key) VALUES ('order.paid', 'dev-ops', " + ORDER_T3
                + ", 'IT-TE-POS-CTRL', 'v1', '{}', 'order.paid:manual-control')");
        assertThat(eventCount(TradeEventType.ORDER_PAID, ORDER_T3))
                .as("换键要有第二行 ⇒ 唯一键在位、且表允许同单多阶段").isEqualTo(2L);
    }

    @Test
    @DisplayName("T4 四类来源：dev-ops / ops-repair / pay-query 各发一发 ⇒ source 读数互不相同")
    void t4_eachEntryStampsItsOwnSource() {
        portalOrderService.paySuccess(ORDER_T4_A, 1, TradeEventRecorder.SOURCE_DEV_OPS);
        portalOrderService.paySuccess(ORDER_T4_B, 2, TradeEventRecorder.SOURCE_OPS_REPAIR);
        portalOrderServiceBySn(ORDER_T4_C);   // pay-query 走的是 paySuccessByOrderSn 那条入口

        String sources = scalarString("SELECT GROUP_CONCAT(DISTINCT source ORDER BY source)"
                + " FROM ops_trade_event WHERE order_id IN (" + ORDER_T4_A + "," + ORDER_T4_B + "," + ORDER_T4_C + ")");
        assertThat(sources).as("三条入口的 source 必须各自独立可读").isEqualTo("dev-ops,ops-repair,pay-query");

        // 第四源 alipay-notify 由 T5 那一格（真入口 notify()）负责，⛔ 不在这里拿常量自证
        assertThat(eventCount(TradeEventType.ORDER_PAID, ORDER_T4_A)).isEqualTo(1L);
        assertThat(eventCount(TradeEventType.ORDER_PAID, ORDER_T4_B)).isEqualTo(1L);
        assertThat(eventCount(TradeEventType.ORDER_PAID, ORDER_T4_C)).isEqualTo(1L);
    }

    @Test
    @DisplayName("T5 H2 转实：验签失败的通知 ⇒ pay.callback.rejected 落账（真入口，非拼常量）")
    void t5_rejectedCallbackIsLedgered() {
        Map<String, String> tampered = new HashMap<>();
        tampered.put("out_trade_no", "IT-TE-REJECT-1");
        tampered.put("trade_status", "TRADE_SUCCESS");
        tampered.put("total_amount", "198.00");
        tampered.put("sign", "not-a-real-signature");
        tampered.put("sign_type", "RSA2");

        assertThat(alipayService.notify(tampered)).as("被拒的通知照旧回 failure（既有行为不改）").isEqualTo("failure");

        String rows = scalarString("SELECT CONCAT(event_type,'|',source,'|',IFNULL(order_sn,'-'))"
                + " FROM ops_trade_event WHERE order_sn = 'IT-TE-REJECT-1'");
        assertThat(rows).as("H2「回调到达但被拒」从此有一条可读的账")
                .isEqualTo("pay.callback.rejected|alipay-notify|IT-TE-REJECT-1");
        assertThat(scalarString("SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.stage'))"
                + " FROM ops_trade_event WHERE order_sn = 'IT-TE-REJECT-1'"))
                .as("拒因要可读：sign = 验签没过").isEqualTo("sign");
    }

    @Test
    @DisplayName("T1 开关关：主流程三条既有副作用读数逐字不变、台账零行")
    void t1_disabledSwitchKeepsMainFlowByteIdentical() {
        setSwitch(false);
        assertThat(recorder.isEnabled()).as("反射确实把开关翻下去了").isFalse();

        long stockBefore = skuLong(SKU_T1, "stock");
        long lockBefore = skuLong(SKU_T1, "lock_stock");
        assertThat(portalOrderService.paySuccess(ORDER_T1, 1, TradeEventRecorder.SOURCE_DEV_OPS))
                .as("关档下入账照旧返回明细行数").isEqualTo(1L);

        assertThat(orderStatus(ORDER_T1)).as("关档：状态仍推到 1").isEqualTo(1L);
        assertThat(skuLong(SKU_T1, "stock")).as("关档：扣减量与开档同一读法").isEqualTo(stockBefore - QTY);
        assertThat(skuLong(SKU_T1, "lock_stock")).as("关档：释放量与开档同一读法").isEqualTo(lockBefore - QTY);
        assertThat(eventCount(TradeEventType.ORDER_PAID, ORDER_T1))
                .as("关档：一条台账都不许写（这是 §8 的代码面回滚）").isEqualTo(0L);
    }

    // ---------------------------------------------------------------- 工装

    /** pay-query 那条入口走的是 orderSn 版；订单号由夹具按 'IT-PS-<id>' 生成 */
    private void portalOrderServiceBySn(long orderId) {
        portalOrderService.paySuccessByOrderSn("IT-PS-" + orderId, 1, TradeEventRecorder.SOURCE_PAY_QUERY);
    }

    /** 🔴 反射翻的是 Spring 容器里那一枚 bean（`@Value` 在装配期就把字段定死了，⛔ 不是 new 出来的第二枚实例） */
    private void setSwitch(boolean enabled) {
        try {
            java.lang.reflect.Field f = TradeEventRecorder.class.getDeclaredField("enabled");
            f.setAccessible(true);
            f.set(recorder, enabled);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("翻不动开关 = 判据没测到东西：" + e.getMessage(), e);
        }
    }

    private static void insertUnpaidOrder(long orderId, long skuId, int stock, int lockStock) {
        MallMysqlContainer.update(
                "INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock)"
                        + " VALUES (" + skuId + ", " + PRODUCT_ID + ", 'IT-SKU-" + skuId + "', 99.00,"
                        + " " + stock + ", " + lockStock + ")",
                "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                        + " source_type, total_amount, pay_amount, confirm_status, delete_status,"
                        + " receiver_name, receiver_phone)"
                        + " VALUES (" + orderId + ", " + MEMBER_ID + ", 'IT-PS-" + orderId + "', NOW(), 0, 0, 0,"
                        + " 1, 198.00, 198.00, 0, 0, 'IT name', '19900099600')",
                "INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_price,"
                        + " product_quantity, product_sku_id, product_sku_code)"
                        + " VALUES (" + (orderId * 10) + ", " + orderId + ", 'IT-PS-" + orderId + "', " + PRODUCT_ID + ","
                        + " 'IT-trade-event', 99.00, " + QTY + ", " + skuId + ", 'IT-SKU-" + skuId + "')");
    }

    private static String idsCsv() {
        return java.util.List.of(ORDER_T2_FAIL, ORDER_T2_OK, ORDER_T3, ORDER_T4_A, ORDER_T4_B, ORDER_T4_C, ORDER_T1)
                .stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    private static String skuIdsCsv() {
        return java.util.List.of(SKU_T2_FAIL, SKU_T2_OK, SKU_T3, SKU_T4_A, SKU_T4_B, SKU_T4_C, SKU_T1)
                .stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    private static long eventCount(TradeEventType type, long orderId) {
        return scalar("SELECT COUNT(*) FROM ops_trade_event WHERE event_type = '" + type.code()
                + "' AND order_id = " + orderId);
    }

    private static long scalar(String sql) {
        return MallMysqlContainer.scalarLong(sql);
    }

    private static String scalarString(String sql) {
        return MallMysqlContainer.scalarString(sql);
    }

    private static long skuLong(long skuId, String column) {
        return scalar("SELECT " + column + " FROM pms_sku_stock WHERE id = " + skuId);
    }

    private static long orderStatus(long orderId) {
        return scalar("SELECT status FROM oms_order WHERE id = " + orderId);
    }

}
