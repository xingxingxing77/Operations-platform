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

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MO-M11 工单 **11-4** 判据（卡 M11）：后台**软删**的**状态门**。
 *
 * <p>改前（判据先行应当红）：{@code OmsOrderServiceImpl#delete(List)} 的 example 只带
 * {@code delete_status = 0} ⇒ 🔴 **任意状态（含"已付款待发货"）都能被软删**；而会员侧
 * {@code OmsPortalOrderServiceImpl#deleteOrder} 一直是「只能删除已完成(3)或已关闭(4)的订单」。
 * 缺的那一半 = {@code AND status IN (3,4)}（与会员侧同口径）。
 *
 * <p>四格：① 已完成(3) ⇒ 可删（1 行、`delete_status=1`）；② 已关闭(4) ⇒ 可删；
 * ③ **已付款待发货(1) ⇒ 0 行 且 `delete_status` 仍 0**（承重格）；④ 待付款(0) ⇒ 0 行。
 * 其中 ①② 是「不误伤」的阳性面，③④ 是状态门本身。
 *
 * <p>🔴 变异锚点：把新加的 {@code andStatusIn(Arrays.asList(3,4))} 摘掉 ⇒ ③④ 恰红。
 * 夹具号段 995_7xx，{@code @AfterEach} 删净（只删本类造的行）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-m11-softdel-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
class OmsOrderSoftDeleteGuardIT {

    private static final long ORDER_DONE = 995_701L;
    private static final long ORDER_CLOSED = 995_702L;
    private static final long ORDER_PAID = 995_703L;
    private static final long ORDER_PENDING = 995_704L;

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

    private void seed(long id, int status) {
        jdbc.update("DELETE FROM oms_order WHERE id = ?", id);
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone)"
                + " VALUES (?, 995704, ?, NOW() - INTERVAL 5 DAY, ?, 2, 0, 1, 10.00, 10.00, 0, 0, 'IT-11-4', '19900000002')",
                id, "IT-M11-" + id, status);
    }

    private Integer deleteStatusOf(long id) {
        return jdbc.queryForObject("SELECT delete_status FROM oms_order WHERE id = ?", Integer.class, id);
    }

    @AfterEach
    void cleanup() {
        for (long id : new long[]{ORDER_DONE, ORDER_CLOSED, ORDER_PAID, ORDER_PENDING}) {
            jdbc.update("DELETE FROM oms_order WHERE id = ?", id);
        }
    }

    @Test
    @DisplayName("11-4①：已完成(3) ⇒ 可软删")
    void finishedCanBeDeleted() {
        seed(ORDER_DONE, 3);
        assertThat(orderService.delete(Collections.singletonList(ORDER_DONE))).isEqualTo(1);
        assertThat(deleteStatusOf(ORDER_DONE)).isEqualTo(1);
    }

    @Test
    @DisplayName("11-4②：已关闭(4) ⇒ 可软删")
    void closedCanBeDeleted() {
        seed(ORDER_CLOSED, 4);
        assertThat(orderService.delete(Collections.singletonList(ORDER_CLOSED))).isEqualTo(1);
        assertThat(deleteStatusOf(ORDER_CLOSED)).isEqualTo(1);
    }

    @Test
    @DisplayName("11-4③：已付款待发货(1) ⇒ 0 行且 delete_status 仍 0（承重格）")
    void paidOrderMustNotBeDeleted() {
        seed(ORDER_PAID, 1);
        List<Long> ids = Collections.singletonList(ORDER_PAID);
        assertThat(orderService.delete(ids)).as("已付款的订单绝不许被后台软删").isZero();
        assertThat(deleteStatusOf(ORDER_PAID)).as("被拒之后 delete_status 必须仍是 0").isZero();
    }

    @Test
    @DisplayName("11-4④：待付款(0) ⇒ 0 行")
    void pendingOrderMustNotBeDeleted() {
        seed(ORDER_PENDING, 0);
        assertThat(orderService.delete(Collections.singletonList(ORDER_PENDING))).isZero();
        assertThat(deleteStatusOf(ORDER_PENDING)).isZero();
    }
}
