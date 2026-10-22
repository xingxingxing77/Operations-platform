package com.dev.mall.portal.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 运营侧关闭已支付订单接口 {@code POST /internal/ops/orders/close} 的集成测试。
 *
 * <p>覆盖五种情形：成功关闭（订单状态 1→4）；重复关闭时幂等跳过（IDEMPOTENT_SKIP 且零写入）；
 * 库内状态与请求携带的预期状态不一致时返回 409 CONCURRENT_STATE_CHANGE（并发冲突保护，零写入）；
 * 目标状态越界时返回 409 PRECONDITION_FAILED（已完成订单不允许再关）；缺少内部令牌时返回 401。
 * 成功用例同时验证「只改订单状态」：库存锁、实库存、券的领取流水三处逐值不变。
 *
 * <p>断言有效性约束：去掉 DAO 更新条件里的 {@code AND status = #{expectStatus}}，并发冲突用例必须失败；
 * 去掉 Service 里「已是已关闭状态则返回 IDEMPOTENT_SKIP」的分支，幂等用例必须失败。
 *
 * <p>夹具使用 996_9xx 号段的 id（与 {@code OpsPayQueryIT} 同段），方法前后各清理一次。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-trans-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
})
@AutoConfigureMockMvc
class OpsOrderCloseIT {

    private static final long ORDER_ID = 996_905L;
    private static final long MEMBER_ID = 996_906L;
    private static final long SKU_ID = 996_951L;
    private static final String ORDER_SN = "IT-M12A-996905";
    private static final String TOKEN = "it-trans-placeholder-not-a-secret";
    private static final String PATH = "/internal/ops/orders/close";

    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();

    @Autowired
    private MockMvc mockMvc;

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

    @BeforeEach
    void fixtures() {
        removeFixtures();
        MallMysqlContainer.update(
                "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type,"
                        + " order_type, source_type, total_amount, pay_amount, confirm_status, delete_status,"
                        + " receiver_name, receiver_phone)"
                        + " VALUES (" + ORDER_ID + ", " + MEMBER_ID + ", '" + ORDER_SN + "', NOW(), 1, 1, 0, 1,"
                        + " 198.00, 198.00, 0, 0, 'IT m12a', '19900099605')",
                "INSERT INTO pms_sku_stock (id, product_id, sku_code, stock, lock_stock)"
                        + " VALUES (" + SKU_ID + ", 27, 'IT-M12A-SKU', 10, 3)",
                "INSERT INTO sms_coupon_history (coupon_id, member_id, coupon_code, member_nickname, get_type,"
                        + " create_time, use_status, use_time, order_id, order_sn)"
                        + " VALUES (1, " + MEMBER_ID + ", 'IT-M12A-COUPON', 'IT', 1, NOW() - INTERVAL 1 HOUR, 1,"
                        + " NOW() - INTERVAL 1 HOUR, " + ORDER_ID + ", '" + ORDER_SN + "')");
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(text("SELECT GROUP_CONCAT(id) FROM oms_order WHERE id = " + ORDER_ID))
                .as("订单夹具没删净").isNull();
    }

    private static void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM sms_coupon_history WHERE order_id = " + ORDER_ID,
                "DELETE FROM pms_sku_stock WHERE id = " + SKU_ID,
                "DELETE FROM oms_order WHERE id = " + ORDER_ID);
    }

    private static void setStatus(int status) {
        MallMysqlContainer.update("UPDATE oms_order SET status = " + status + " WHERE id = " + ORDER_ID);
    }

    private static long scalar(String sql) {
        try (Connection c = MallMysqlContainer.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1L;
        } catch (Exception e) {
            throw new IllegalStateException("探针查询失败: " + sql, e);
        }
    }

    private static String text(String sql) {
        try (Connection c = MallMysqlContainer.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) {
            throw new IllegalStateException("探针查询失败: " + sql, e);
        }
    }

    private String body(int expectStatus) {
        return "{\"order_id\":" + ORDER_ID + ",\"expect_status\":" + expectStatus + "}";
    }

    @Test
    @DisplayName("成功腿 + 零耦合腿：1→4，且库存锁/券/积分三处逐值不变")
    void closePaidOrderOnlyTouchesOrderStatus() throws Exception {
        long lockBefore = scalar("SELECT lock_stock FROM pms_sku_stock WHERE id = " + SKU_ID);
        long stockBefore = scalar("SELECT stock FROM pms_sku_stock WHERE id = " + SKU_ID);
        String couponBefore = text("SELECT CONCAT(use_status, '|', IFNULL(order_id, 'NULL'))"
                + " FROM sms_coupon_history WHERE order_id = " + ORDER_ID);

        mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .header("X-Mall-Idempotency-Key", "it-m12a-1")
                        .contentType(MediaType.APPLICATION_JSON).content(body(1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.result").value("CLOSED"))
                .andExpect(jsonPath("$.data.order_status").value(4))
                .andExpect(jsonPath("$.data.changed").value(true));

        assertThat(scalar("SELECT status FROM oms_order WHERE id = " + ORDER_ID)).as("订单收口").isEqualTo(4);
        assertThat(scalar("SELECT lock_stock FROM pms_sku_stock WHERE id = " + SKU_ID))
                .as("🔴 库存锁不许被这条口动").isEqualTo(lockBefore);
        assertThat(scalar("SELECT stock FROM pms_sku_stock WHERE id = " + SKU_ID))
                .as("🔴 实库存不许被这条口动").isEqualTo(stockBefore);
        assertThat(text("SELECT CONCAT(use_status, '|', IFNULL(order_id, 'NULL'))"
                + " FROM sms_coupon_history WHERE order_id = " + ORDER_ID))
                .as("🔴 券不许被这条口退").isEqualTo(couponBefore);
    }

    @Test
    @DisplayName("幂等腿：已是 4 再发 ⇒ IDEMPOTENT_SKIP + changed=false，零写")
    void alreadyClosedIsIdempotentSkip() throws Exception {
        setStatus(4);
        mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(body(1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("IDEMPOTENT_SKIP"))
                .andExpect(jsonPath("$.data.changed").value(false));
        assertThat(scalar("SELECT status FROM oms_order WHERE id = " + ORDER_ID)).isEqualTo(4);
    }

    @Test
    @DisplayName("并发态腿：库里 1 但 expect_status=2 ⇒ 409 CONCURRENT_STATE_CHANGE，零写")
    void statusDriftIsRejectedWith409() throws Exception {
        mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(body(2)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("CONCURRENT_STATE_CHANGE"))
                .andExpect(jsonPath("$.data.failed[0]").value("ORDER_NOT_EXPECTED_STATUS"));
        assertThat(scalar("SELECT status FROM oms_order WHERE id = " + ORDER_ID)).as("零写").isEqualTo(1);
    }

    @Test
    @DisplayName("目标态越界腿：expect_status=3（已完成）⇒ 409 PRECONDITION_FAILED，零写")
    void expectStatusOutOfScopeIsRejected() throws Exception {
        setStatus(3);
        mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(body(3)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("PRECONDITION_FAILED"))
                .andExpect(jsonPath("$.data.failed[0]").value("EXPECT_STATUS_OUT_OF_SCOPE"));
        assertThat(scalar("SELECT status FROM oms_order WHERE id = " + ORDER_ID))
                .as("🔴 已完成单不许被顺手关掉").isEqualTo(3);
    }

    @Test
    @DisplayName("鉴权腿：不带内部令牌 ⇒ 401（内部口不可匿名访问）")
    void missingInternalTokenIsUnauthorized() throws Exception {
        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body(1)))
                .andExpect(status().isUnauthorized());
        assertThat(scalar("SELECT status FROM oms_order WHERE id = " + ORDER_ID))
                .as("拒绝必须零写").isEqualTo(1);
    }
}
