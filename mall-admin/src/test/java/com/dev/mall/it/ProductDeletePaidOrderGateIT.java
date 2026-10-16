package com.dev.mall.it;

import com.dev.mall.service.PmsProductService;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MO-D104-2b · 后台**商品软删**（{@code POST /product/update/deleteStatus} → {@code PmsProductService.updateDeleteStatus}）
 * 改前的形态是「{@code WHERE id IN (...)} 一句话，任意状态都能软删，重复点第二次也算改成功」⇒
 * 本类钉两件事：① **状态门** = 商品上挂着**已付款未完成**的订单（{@code oms_order.status} 1/2 且订单未软删）⇒ 拒删；
 * ② **状态 CAS** = 只动 {@code delete_status <> 目标值} 的行 ⇒ 重复操作第二次拿 0 行。
 *
 * <p>🔴 门只管「删」这个方向：恢复（{@code deleteStatus=0}）不许被同一道门挡住 ——
 * D104 第 2 条的代价①明文「CAS 让既有合法调用路径拿 0 行 ⇒ 必须回滚那一处」，格 ⑤ 就是那条路的读数。
 *
 * <p>🔴 变异锚点（各只摘一枚，看红的是哪几格）：摘**门** ⇒ ①⑥ 恰红；摘 **CAS 谓词** ⇒ ④ 恰红；
 * 把门的 {@code status in (1,2)} 放宽成全状态 ⇒ ②③ 红（门过宽同样是不该交付的形态）。
 *
 * <p>夹具号段 998_3xx / 995_9xx，{@code @AfterEach} 删净本类造的行；⛔ 不碰种子商品与
 * {@code pms_sku_stock} 的 98/102（改前无守卫 SQL 的一手证据行）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-d104-2b-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
class ProductDeletePaidOrderGateIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-d104-2b-" + UUID.randomUUID();

    private static final long P_PAID = 998_301L;
    private static final long P_UNPAID = 998_302L;
    private static final long P_DONE = 998_303L;
    private static final long P_CLEAN = 998_304L;
    private static final long P_RESTORED = 998_305L;
    private static final long O_PAID = 995_901L;
    private static final long O_UNPAID = 995_902L;
    private static final long O_DONE = 995_903L;
    private static final long O_RESTORED = 995_904L;
    private static final String PRODUCTS = P_PAID + "," + P_UNPAID + "," + P_DONE + "," + P_CLEAN + "," + P_RESTORED;
    private static final String ORDERS = O_PAID + "," + O_UNPAID + "," + O_DONE + "," + O_RESTORED;

    @Autowired
    private PmsProductService productService;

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
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    /** 商品 + 一笔挂在其上的订单（status 由入参给）；订单本身未软删。 */
    private void seedProduct(long productId, int deleteStatus, long orderId, Integer orderStatus) {
        jdbc.update("DELETE FROM oms_order_item WHERE order_id IN (SELECT id FROM oms_order WHERE id = ?)", orderId);
        jdbc.update("DELETE FROM oms_order WHERE id = ?", orderId);
        jdbc.update("DELETE FROM pms_product WHERE id = ?", productId);
        jdbc.update("INSERT INTO pms_product (id, name, product_sn, price, stock, delete_status, publish_status, sub_title)"
                        + " VALUES (?, ?, ?, 99.00, 100, ?, 1, 'IT-D104-2b')",
                productId, "IT-D104-2b-" + productId, "IT-SN-" + productId, deleteStatus);
        if (orderStatus != null) {
            jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                            + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone)"
                            + " VALUES (?, 995900, ?, NOW() - INTERVAL 5 DAY, ?, 2, 0, 1, 10.00, 10.00, 0, 0, 'IT-D104-2b', '19900000003')",
                    orderId, "IT-D104-2B-" + orderId, orderStatus);
            jdbc.update("INSERT INTO oms_order_item (id, order_id, product_id, product_name, real_amount, product_quantity)"
                    + " VALUES (?, ?, ?, ?, 10.00, 1)", orderId + 10, orderId, productId, "IT-D104-2b-item-" + productId);
        }
    }

    private Integer deleteStatusOf(long productId) {
        return jdbc.queryForObject("SELECT delete_status FROM pms_product WHERE id = ?", Integer.class, productId);
    }

    private void seedAll() {
        seedProduct(P_PAID, 0, O_PAID, 1);       // 已付款待发货 ⇒ 该被挡
        seedProduct(P_UNPAID, 0, O_UNPAID, 0);   // 未付款 ⇒ 照常删
        seedProduct(P_DONE, 0, O_DONE, 3);       // 已完成 ⇒ 照常删（门不许过宽）
        seedProduct(P_CLEAN, 0, 0L, null);       // 无单 ⇒ 照常删 + 重复点名用
        seedProduct(P_RESTORED, 1, O_RESTORED, 1); // 已软删 + 已付款单 ⇒ 恢复方向不许被挡
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM oms_order_item WHERE order_id IN (" + ORDERS + ")");
        jdbc.update("DELETE FROM oms_order WHERE id IN (" + ORDERS + ")");
        jdbc.update("DELETE FROM pms_product WHERE id IN (" + PRODUCTS + ")");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pms_product WHERE id >= 998300", Integer.class))
                .as("本类不得留下商品残留").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oms_order WHERE id >= 995900", Integer.class))
                .as("本类不得留下订单残留").isZero();
    }

    @Test
    @DisplayName("2b①：商品挂着已付款未完成订单(status=1) ⇒ 拒删，且 delete_status 逐字仍是 0")
    void paidOrderBlocksSoftDelete() {
        seedAll();
        assertThatThrownBy(() -> productService.updateDeleteStatus(List.of(P_PAID), 1))
                .as("已付款单占着的商品不许软删").hasMessageContaining("已付款");
        assertThat(deleteStatusOf(P_PAID)).as("拒删必须是「一个字都没动」，不是删了再补").isZero();
    }

    @Test
    @DisplayName("2b②：只有未付款单(status=0) ⇒ 照常删（阳性对照：门不许顺手把在途未付的也挡了）")
    void unpaidOrderDoesNotBlock() {
        seedAll();
        assertThat(productService.updateDeleteStatus(List.of(P_UNPAID), 1)).isEqualTo(1);
        assertThat(deleteStatusOf(P_UNPAID)).isOne();
    }

    @Test
    @DisplayName("2b③：已完成单(status=3) ⇒ 照常删（门过宽 = 后台再也删不掉历史商品）")
    void completedOrderDoesNotBlock() {
        seedAll();
        assertThat(productService.updateDeleteStatus(List.of(P_DONE), 1)).isEqualTo(1);
        assertThat(deleteStatusOf(P_DONE)).isOne();
    }

    @Test
    @DisplayName("2b④：无单商品连删两次 ⇒ 第一次 1 行、第二次 0 行，且 delete_status 逐字同值（状态 CAS）")
    void repeatDeleteSecondCallAffectsZeroRows() {
        seedAll();
        assertThat(productService.updateDeleteStatus(List.of(P_CLEAN), 1))
                .as("第一发必须真改到 1 行，否则第二发的 0 行是恒真").isEqualTo(1);
        assertThat(deleteStatusOf(P_CLEAN)).isOne();
        assertThat(productService.updateDeleteStatus(List.of(P_CLEAN), 1))
                .as("重复点名第二发必须拿 0 行").isZero();
        assertThat(deleteStatusOf(P_CLEAN)).as("第二发不许再碰这一列").isOne();
    }

    @Test
    @DisplayName("2b⑤：恢复方向(deleteStatus=0) 带着已付款单 ⇒ 照样放行（CAS 与门都不许误伤这条既有合法路径）")
    void restoreDirectionIsNotBlockedByTheGate() {
        seedAll();
        assertThat(deleteStatusOf(P_RESTORED)).as("前置：这枚商品是已软删状态").isOne();
        assertThat(productService.updateDeleteStatus(List.of(P_RESTORED), 0))
                .as("把已软删的商品恢复回来，不该被「有已付款单」这道删的方向的门挡住").isEqualTo(1);
        assertThat(deleteStatusOf(P_RESTORED)).isZero();
    }

    @Test
    @DisplayName("2b⑥：批量点名 [被挡的, 干净的] ⇒ 整批拒，干净那枚也没被删一半")
    void batchRefusesAtomically() {
        seedAll();
        assertThatThrownBy(() -> productService.updateDeleteStatus(List.of(P_PAID, P_CLEAN), 1))
                .hasMessageContaining("已付款");
        assertThat(deleteStatusOf(P_PAID)).as("被挡的那枚没动").isZero();
        assertThat(deleteStatusOf(P_CLEAN)).as("同批那枚也不许先删掉一半——拒就整批拒").isZero();
    }
}
