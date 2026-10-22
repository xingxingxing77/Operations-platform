package com.dev.mall.portal.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * internal 主动查单接口 {@code GET /internal/ops/payments/active-query} 的运行时行为：
 * 契约形状、场景到支付状态的映射、错误码与身份校验。
 *
 * <p>查单事实由 local 查单桩提供：它读 {@code ops_fault_injection} 的活动注入行（active=1，按 order_id 取最新），
 * 把场景映射成通道侧结果——CALLBACK_LOST / TX_ROLLBACK 视为支付成功且金额一致；
 * AMOUNT_MISMATCH 三个变体视为成功但金额逐分偏移；NORMAL_DELAY 视为等待付款；
 * 无活动行且订单已关（status=4/5）返回 TRADE_CLOSED；
 * 其余一律失败关闭：返回 409 CHANNEL_UNAVAILABLE，不静默调用真实支付渠道，未标注的场景也不猜。
 *
 * <p>身份与入参：orderSn 与 orderId 同传但指向不同订单时 409 ORDER_IDENTITY_MISMATCH（orderId 可省，同传必须核对）；
 * 订单不存在 404 ORDER_NOT_FOUND。
 *
 * <p>夹具号段 996_9xx：{@code SeckillGuardIT} 的收尾守卫要求 98 万以上号段清空，
 * 因此 {@code @AfterEach} 删净本类夹具并断言该号段无残留。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.ops.pay-query.channel=local",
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
class OpsPayQueryIT {

    private static final long ORDER_ID = 996_902L;
    private static final long MEMBER_ID = 996_904L;
    private static final String ORDER_SN = "IT-M3B-996902";
    private static final String TOKEN = "it-trans-placeholder-not-a-secret";
    private static final String PATH = "/internal/ops/payments/active-query";

    /** 每次跑都不同的随机串：只为让 sa-token 的 jwt 模式起得来，不落任何像凭据的字面量 */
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
        MallMysqlContainer.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type,"
                + " order_type, source_type, total_amount, pay_amount, confirm_status, delete_status,"
                + " receiver_name, receiver_phone)"
                + " VALUES (" + ORDER_ID + ", " + MEMBER_ID + ", '" + ORDER_SN + "', NOW(), 0, 1, 0, 1,"
                + " 198.00, 198.00, 0, 0, 'IT m3b', '19900099600')");
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(text("SELECT GROUP_CONCAT(id) FROM oms_order WHERE id >= 980000"))
                .as("99 万段残留（本类夹具没删净）").isNull();
    }

    private static void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM ops_fault_injection WHERE order_id = " + ORDER_ID,
                "DELETE FROM oms_order WHERE id = " + ORDER_ID);
    }

    /** 往 {@code ops_fault_injection} 插一条 active=1 的注入夹具行：三个标注列的取值不影响查单桩，按统一形状填全。 */
    private static void insertLedger(String scenario) {
        MallMysqlContainer.update("INSERT INTO ops_fault_injection (scenario, order_id, expect_root_cause,"
                + " expected_action, forbidden_action, active) VALUES ('" + scenario + "', " + ORDER_ID
                + ", 'PAY_ORDER_MISMATCH', 'reconcile_order_payment', NULL, 1)");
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

    @Test
    @DisplayName("契约形状：成功夹具 ⇒ TRADE_SUCCESS + 金额逐分一致 + order_id 贯穿（orderId 可省，同传必须核）")
    void contractShapeForSuccessScenario() throws Exception {
        insertLedger("A_CALLBACK_LOST_PLAIN");

        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .param("orderSn", ORDER_SN).param("orderId", String.valueOf(ORDER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.order_id").value((int) ORDER_ID))
                .andExpect(jsonPath("$.data.order_sn").value(ORDER_SN))
                .andExpect(jsonPath("$.data.trade_status").value("TRADE_SUCCESS"))
                .andExpect(jsonPath("$.data.amount").value("198.00"))
                .andExpect(jsonPath("$.data.currency").value("CNY"))
                .andExpect(jsonPath("$.data.channel").value("local_stub"))
                .andExpect(jsonPath("$.data.queried_at").isNotEmpty());

        // orderId 推荐同传而非必传：不带它也要出同一份事实（服务端仍以订单号定主键）
        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .param("orderSn", ORDER_SN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.order_id").value((int) ORDER_ID));
    }

    @Test
    @DisplayName("金额三变体：短 1 分 / 多 1 元 / 零 —— 通道金额必须逐变体体现")
    void amountMismatchVariantsShiftTheChannelFact() throws Exception {
        long ledgerId = -1;
        for (String[] pair : new String[][]{
                {"PAY_AMOUNT_MISMATCH_SHORT_1CENT", "197.99"},
                {"PAY_AMOUNT_MISMATCH_OVER_1YUAN", "199.00"},
                {"PAY_AMOUNT_MISMATCH_ZERO", "0.00"}}) {
            if (ledgerId == -1) {
                insertLedger(pair[0]);
                ledgerId = scalar("SELECT id FROM ops_fault_injection WHERE order_id = " + ORDER_ID);
            } else {
                MallMysqlContainer.update("UPDATE ops_fault_injection SET scenario = '" + pair[0]
                        + "' WHERE id = " + ledgerId);
            }
            mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN).param("orderSn", ORDER_SN))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(200))
                    .andExpect(jsonPath("$.data.trade_status").value("TRADE_SUCCESS"))
                    .andExpect(jsonPath("$.data.amount").value(pair[1]));
        }
    }

    @Test
    @DisplayName("等待付款两变体：WAIT_BUYER_PAY（正常延迟不升级为异常）")
    void normalDelayReadsAsWaitingBuyer() throws Exception {
        insertLedger("NORMAL_DELAY_WAITING_BUYER");
        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN).param("orderSn", ORDER_SN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trade_status").value("WAIT_BUYER_PAY"));
        MallMysqlContainer.update("UPDATE ops_fault_injection SET scenario = 'NORMAL_DELAY_TRADE_CREATED'"
                + " WHERE order_id = " + ORDER_ID);
        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN).param("orderSn", ORDER_SN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trade_status").value("WAIT_BUYER_PAY"));
    }

    @Test
    @DisplayName("关闭态：无活动夹具 + 订单 status=4 ⇒ TRADE_CLOSED（正常，等超时任务收尾）")
    void closedOrderReadsAsTradeClosed() throws Exception {
        MallMysqlContainer.update("UPDATE oms_order SET status = 4 WHERE id = " + ORDER_ID);
        assertThat(scalar("SELECT COUNT(*) FROM ops_fault_injection WHERE order_id = " + ORDER_ID
                + " AND active = 1")).as("前置：无活动夹具行").isZero();
        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN).param("orderSn", ORDER_SN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.trade_status").value("TRADE_CLOSED"));
    }

    @Test
    @DisplayName("通道不可用：订单在跑（status=0）但无夹具匹配 ⇒ 409 CHANNEL_UNAVAILABLE（失败关闭）")
    void channelUnavailableWhenNoFixtureMatch() throws Exception {
        assertThat(scalar("SELECT COUNT(*) FROM ops_fault_injection WHERE order_id = " + ORDER_ID))
                .as("前置：台账无此单").isZero();
        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN).param("orderSn", ORDER_SN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("CHANNEL_UNAVAILABLE")))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("失败关闭")));
    }

    @Test
    @DisplayName("未标注场景：台账里有行也不猜 ⇒ 409（⛔ 不许默认成成功或等待）")
    void unknownScenarioFailsClosed() throws Exception {
        insertLedger("NOT_A_SEEDED_SCENARIO");
        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN).param("orderSn", ORDER_SN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(409));
    }

    @Test
    @DisplayName("身份不一致：orderSn 与 orderId 指向不同订单 ⇒ 409 ORDER_IDENTITY_MISMATCH")
    void identityMismatchIsRefused() throws Exception {
        insertLedger("A_CALLBACK_LOST_PLAIN");
        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .param("orderSn", ORDER_SN).param("orderId", String.valueOf(ORDER_ID + 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("ORDER_IDENTITY_MISMATCH")));
    }

    @Test
    @DisplayName("查无此单：404 ORDER_NOT_FOUND")
    void orderNotFoundReads404() throws Exception {
        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .param("orderSn", "IT-M3B-NO-SUCH-ORDER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("ORDER_NOT_FOUND")));
    }
}
