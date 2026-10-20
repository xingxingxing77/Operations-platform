package com.dev.mall.it;

import com.dev.mall.service.OmsOrderService;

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

import java.sql.Timestamp;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MO-WRAP-R1 承接判据：{@code restore_order_visibility} 执行件
 * （{@code OmsOrderServiceImpl#restoreVisibility}，上一棒在途半件收编，本批补齐判据与证明）。
 *
 * <p>四格：① 待发货(1) 被软删 ⇒ 恢复 1 行且 {@code status}/{@code payment_time} 一字不动；
 * ② 已发货(2) 同上（{1,2} 两支都要证）；③ **反向门承重格**：已完成(3) 被软删是正常业务态
 * ⇒ 0 行且 {@code delete_status} 仍 1；④ 幂等：本来就可见 ⇒ 0 行。
 *
 * <p>🔴 变异锚点：摘 {@code andStatusIn(1,2)} ⇒ ③ 恰红；摘 {@code andDeleteStatusEqualTo(1)}
 * ⇒ ④ 恰红（可见单也会被重写 1 行）。夹具号段 995_8xx（与 11-4 的 995_7xx 错开），
 * {@code @AfterEach} 删净（只删本类造的行）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-a5-restore-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
class RestoreOrderVisibilityRepairIT {

    private static final long ORDER_PAID_UNSHIPPED = 995_801L;
    private static final long ORDER_SHIPPED = 995_802L;
    private static final long ORDER_FINISHED_SOFT_DELETED = 995_803L;
    private static final long ORDER_ALREADY_VISIBLE = 995_804L;

    @Autowired
    private OmsOrderService orderService;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
    }

    /** 造一枚 {@code payment_time} 非空的订单（软删状态由 status/delete_status 参数定）。 */
    private void seed(long id, int status, int deleteStatus) {
        jdbc.update("DELETE FROM oms_order WHERE id = ?", id);
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status, payment_time,"
                + " receiver_name, receiver_phone)"
                + " VALUES (?, 995801, ?, NOW() - INTERVAL 5 DAY, ?, 2, 0, 1, 10.00, 10.00, 0, ?,"
                + " NOW() - INTERVAL 4 DAY, 'IT-A5', '19900000003')",
                id, "IT-A5-" + id, status, deleteStatus);
    }

    private Map<String, Object> rowOf(long id) {
        return jdbc.queryForMap(
                "SELECT delete_status, status, payment_time FROM oms_order WHERE id = ?", id);
    }

    @AfterEach
    void cleanup() {
        for (long id : new long[]{ORDER_PAID_UNSHIPPED, ORDER_SHIPPED,
                ORDER_FINISHED_SOFT_DELETED, ORDER_ALREADY_VISIBLE}) {
            jdbc.update("DELETE FROM oms_order WHERE id = ?", id);
        }
    }

    @Test
    @DisplayName("A5①：待发货(1) 被软删 ⇒ 恢复 1 行，status / payment_time 一字不动")
    void unshippedSoftDeletedRestored() {
        seed(ORDER_PAID_UNSHIPPED, 1, 1);
        Map<String, Object> before = rowOf(ORDER_PAID_UNSHIPPED);

        assertThat(orderService.restoreVisibility(ORDER_PAID_UNSHIPPED)).isEqualTo(1);

        Map<String, Object> after = rowOf(ORDER_PAID_UNSHIPPED);
        assertThat(after.get("delete_status")).as("delete_status 回 0").isEqualTo(0);
        assertThat(after.get("status")).as("status 不许被顺手动").isEqualTo(before.get("status"));
        assertThat(after.get("payment_time")).as("payment_time 不许被顺手动")
                .isEqualTo(before.get("payment_time"));
    }

    @Test
    @DisplayName("A5②：已发货(2) 被软删 ⇒ 同样可恢复")
    void shippedSoftDeletedRestored() {
        seed(ORDER_SHIPPED, 2, 1);
        assertThat(orderService.restoreVisibility(ORDER_SHIPPED)).isEqualTo(1);
        assertThat(rowOf(ORDER_SHIPPED).get("delete_status")).isEqualTo(0);
        assertThat(rowOf(ORDER_SHIPPED).get("status")).isEqualTo(2);
    }

    @Test
    @DisplayName("A5③：已完成(3) 被软删是正常业务态 ⇒ 0 行且 delete_status 仍 1（反向门承重格）")
    void finishedSoftDeletedMustNotBeRestored() {
        seed(ORDER_FINISHED_SOFT_DELETED, 3, 1);
        assertThat(orderService.restoreVisibility(ORDER_FINISHED_SOFT_DELETED))
                .as("已完成被软删不许被本动作恢复").isZero();
        assertThat(rowOf(ORDER_FINISHED_SOFT_DELETED).get("delete_status"))
                .as("被拒之后 delete_status 必须仍是 1").isEqualTo(1);
    }

    @Test
    @DisplayName("A5④：本来就可见 ⇒ 0 行（幂等档）")
    void alreadyVisibleIsNoop() {
        seed(ORDER_ALREADY_VISIBLE, 1, 0);
        assertThat(orderService.restoreVisibility(ORDER_ALREADY_VISIBLE)).isZero();
        assertThat(rowOf(ORDER_ALREADY_VISIBLE).get("delete_status")).isEqualTo(0);
    }
}
