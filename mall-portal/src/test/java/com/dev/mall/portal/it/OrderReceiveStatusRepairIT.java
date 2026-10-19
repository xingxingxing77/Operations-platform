package com.dev.mall.portal.it;

import com.dev.mall.portal.service.OpsReconcileService;
import com.dev.mall.portal.service.impl.OpsReconcileServiceImpl;

import org.junit.jupiter.api.AfterEach;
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
 * 卡 A-4（{@code reconcile_receive_status} 执行件）判据：收货状态修复口（MO-A4）。
 *
 * <p>判据钉四件事：
 * <ol>
 *   <li><b>阳性</b>：status=2（已发货）的单 ⇒ RECONCILED + status=3/confirm_status=1/receive_time 落库
 *       （CAS 谓词 = 注册表 lock_rule 逐字）；</li>
 *   <li><b>幂等</b>：已是收货完成态 ⇒ ALREADY_CONSISTENT + 0 行（receive_time ⛔ 被第二次调用刷新）；</li>
 *   <li><b>状态机不猜</b>：status ∉ {2} 且未收货 ⇒ 409 ORDER_NOT_RECEIVABLE；软删 ⇒ 409 SOFT_DELETED；</li>
 *   <li><b>形状</b>：缺参/非法 ⇒ 409；订单不存在 ⇒ 404（⛔ 零行不许读成「一致」）。</li>
 * </ol>
 *
 * <p>🔴 本表只加行（id 在 990_40x 段），⛔ 不动证据行 98/102。
 * 🟡 HTTP 运行时档（令牌 401 / 门控 404 / 真 HTTP 200）在真机 live 档读（本批收口一起交）；
 * 网关执行器与验证器 R1/R2 由 admin 侧单测/IT 覆盖。
 */
@Tag("integration")
@ActiveProfiles("it")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-ma4-placeholder-not-a-secret",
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
class OrderReceiveStatusRepairIT {

    private static final long ORDER_BASE = 990_400L;
    private static final String TEST_ONLY_JWT_SECRET = "it-ma4-transient-" + UUID.randomUUID();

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

    @AfterEach
    void cleanFixtures() {
        jdbc.update("DELETE FROM oms_order WHERE id >= ? AND id < ?", ORDER_BASE, ORDER_BASE + 100);
    }

    /** 造一张订单；status/deleteStatus 由用例给（receive/confirm 列由用例可选补）。 */
    private void seedOrder(long seq, int status, int deleteStatus, boolean received) {
        long orderId = ORDER_BASE + seq;
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                        + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name,"
                        + " receiver_phone, integration, growth)"
                        + " VALUES (?, 990400, ?, NOW() - INTERVAL 2 HOUR, ?, 2, 0, 1, 99.00, 99.00, ?, ?, 'IT-MA4',"
                        + " '19900000004', 0, 0)",
                orderId, 990_400_000L + seq, status, received ? 1 : 0, deleteStatus);
        if (received) {
            jdbc.update("UPDATE oms_order SET receive_time = NOW() - INTERVAL 1 HOUR WHERE id = ?", orderId);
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

    private java.util.Map<String, Object> orderRow(long orderId) {
        return jdbc.queryForMap("SELECT status, confirm_status, receive_time FROM oms_order WHERE id = ?", orderId);
    }

    // ------------------------------------------------------------------ 判据

    @Test
    @DisplayName("①阳性：已发货单(2) ⇒ RECONCILED + status=3/confirm_status=1/receive_time 落库；幂等重入 ⇒ ALREADY_CONSISTENT 0 行")
    void shippedOrderIsReconciledThenIdempotent() {
        seedOrder(1, 2, 0, false);
        long orderId = ORDER_BASE + 1;

        OpsReconcileService.ReceiveStatusOutcome out = opsReconcileService.repairReceiveStatus(orderId);

        assertThat(out.result).as("结论位").isEqualTo("RECONCILED");
        assertThat(out.outcomeCode).isEqualTo("RECONCILED");
        assertThat(out.orderId).isEqualTo(orderId);
        assertThat(out.statusBefore).as("改前状态 = 2（已发货）").isEqualTo(2);
        assertThat(out.updatedRows).as("CAS 真回写 1 行").isEqualTo(1);
        java.util.Map<String, Object> row = orderRow(orderId);
        assertThat(row.get("status")).as("status 2→3").isEqualTo(3);
        assertThat(row.get("confirm_status")).as("confirm_status 置 1").isEqualTo(1);
        assertThat(row.get("receive_time")).as("receive_time 由本次 CAS 写入（注册表 verifier 口径）").isNotNull();
        java.time.LocalDateTime first = (java.time.LocalDateTime) row.get("receive_time");

        // 幂等：第二次调用零写入，receive_time ⛔ 被刷新
        OpsReconcileService.ReceiveStatusOutcome again = opsReconcileService.repairReceiveStatus(orderId);
        assertThat(again.result).isEqualTo("ALREADY_CONSISTENT");
        assertThat(again.updatedRows).as("⛔ 不写").isEqualTo(0);
        assertThat(again.receiveTime).as("幂等读数 = 库里原值").isEqualTo(first.toString());
        assertThat(((java.time.LocalDateTime) orderRow(orderId).get("receive_time"))).isEqualTo(first);
    }

    @Test
    @DisplayName("②状态机不猜：待付款(0)/已付款(1) ⇒ 409 ORDER_NOT_RECEIVABLE（⛔ 不越状态机修）")
    void nonShippedStatusIsRejected() {
        seedOrder(2, 0, 0, false);
        seedOrder(3, 1, 0, false);
        assertThatThrownBy(() -> opsReconcileService.repairReceiveStatus(ORDER_BASE + 2))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(isRejected(e, 409, "ORDER_NOT_RECEIVABLE", null)).isTrue());
        assertThatThrownBy(() -> opsReconcileService.repairReceiveStatus(ORDER_BASE + 3))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(isRejected(e, 409, "ORDER_NOT_RECEIVABLE", null)).isTrue());
        assertThat(orderRow(ORDER_BASE + 2).get("status")).as("账面一格未动").isEqualTo(0);
    }

    @Test
    @DisplayName("③软删 ⇒ 409 SOFT_DELETED（⛔ 软删单不许被「修复收货」摸到）")
    void softDeletedOrderIsRejected() {
        seedOrder(4, 2, 1, false);
        assertThatThrownBy(() -> opsReconcileService.repairReceiveStatus(ORDER_BASE + 4))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(isRejected(e, 409, "SOFT_DELETED", null)).isTrue());
        assertThat(orderRow(ORDER_BASE + 4).get("status")).as("账面一格未动").isEqualTo(2);
    }

    @Test
    @DisplayName("④形状：缺参/非法 ⇒ 409 PRECONDITION_FAILED；订单不存在 ⇒ 404 ORDER_NOT_FOUND")
    void inputShapeAndOrderNotFound() {
        assertThatThrownBy(() -> opsReconcileService.repairReceiveStatus(null))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(isRejected(e, 409, "PRECONDITION_FAILED", "ORDER_ID_REQUIRED")).isTrue());
        assertThatThrownBy(() -> opsReconcileService.repairReceiveStatus(0L))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(isRejected(e, 409, "PRECONDITION_FAILED", "ORDER_ID_INVALID")).isTrue());
        assertThatThrownBy(() -> opsReconcileService.repairReceiveStatus(ORDER_BASE + 99))
                .isInstanceOf(OpsReconcileServiceImpl.Rejected.class)
                .satisfies(e -> assertThat(isRejected(e, 404, "ORDER_NOT_FOUND", null)).isTrue());
    }
}
