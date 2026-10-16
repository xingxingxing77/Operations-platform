package com.dev.mall.portal.it;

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
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MO-D104-7c 支付域事件台账**只读口** {@code GET /internal/ops/trade-events} 的运行时判据。
 *
 * <p>它验的是 7b 那张表「能不能被查到」这一半（细化稿 §4 步骤 2、§5 判据 T5 的后半句）：
 * 诊断线要区分 H1「回调未送达」与 H2「回调到达但被拒」，靠的就是 {@code pay.callback.rejected}
 * 这一行能不能从 HTTP 口读出来 —— 所以本类的承重格是 {@link #t5RejectedCallbackReadsBackThroughThePort()}，
 * ⛔ 不是形状对不对。
 *
 * <p>🔴 <strong>读法只走这一条 HTTP 口</strong>（细化稿 §2 目标 4 + §7 禁做第三条）：{@code ops_reader}/
 * {@code ops_writer} 对 {@code ops_trade_event} 零授权（7b 的 T6 现证过），本口用的是 portal 自己的
 * 应用账号 ⇒ ⛔ 别把「加一条 GRANT」当成这条口的替代方案。
 *
 * <p>🔴 <strong>order_id → order_sn 的解析是这条口的牙</strong>：验签失败的通知里 portal 还没查订单
 * （查不到才谈得上「拒」），那一行只有 {@code order_sn}、{@code order_id} 是 NULL。
 * ⇒ 只按 {@code order_id} 过滤 ⇒ H2 那一行永远读不到 ⇒ 「转实」是假的。变异刀 M1 摘的就是这一半。
 *
 * <p>夹具取档照 {@code TradeEventOutboxIT}：本表**没挂进** {@link MallMysqlContainer#SCHEMA_SCRIPTS}
 * （挂了会红三枚 M1 期「九表」守卫），由本类自己灌 {@code upgrade-trade-event-ledger.sql}。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.trade-event.enabled=true",
        "mall.internal.token=it-trans-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@DisplayName("MO-D104-7c GET /internal/ops/trade-events 只读口（双门 / H2 转实 / 入账可读 / limit）")
class TradeEventReadApiIT {

    private static final String LEDGER_SCRIPT = "upgrade-trade-event-ledger.sql";
    private static final String TOKEN = "it-trans-placeholder-not-a-secret";
    private static final String PATH = "/internal/ops/trade-events";
    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();

    private static final long PRODUCT_ID = 997_001L;
    private static final long MEMBER_ID = 997_301L;

    /** R1 那一单的号：order_sn 与通知回传的 out_trade_no 必须一致（支付宝回传的就是我们的订单号） */
    private static final long ORDER_H2 = 997_101L;
    private static final long SKU_H2 = 997_002L;
    /** 反证格用的另一单：台账里一行都没有 ⇒ ⛔ 没有阳性对照的「零条」不算读数 */
    private static final long ORDER_EMPTY = 997_102L;
    private static final long SKU_EMPTY = 997_003L;
    /** R3 入账事件 + limit 截断（连写三行不同阶段） */
    private static final long ORDER_PAID = 997_103L;
    private static final long SKU_PAID = 997_004L;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private AlipayService alipayService;
    @Autowired
    private OmsPortalOrderService portalOrderService;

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

    @BeforeAll
    static void loadLedgerTable() throws Exception {
        MallMysqlContainer.ensureSchemaLoaded();
        try (java.sql.Connection c = MallMysqlContainer.connect(); java.sql.Statement s = c.createStatement()) {
            s.execute(MallMysqlContainer.readSql(LEDGER_SCRIPT));
            while (s.getMoreResults() || s.getUpdateCount() != -1) {
                // 排空多结果集（与共享夹具同一条处理）
            }
        }
        assertThat(MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM information_schema.tables"
                + " WHERE table_schema = DATABASE() AND table_name = 'ops_trade_event'"))
                .as("脚本灌完，表必须在位（红在这里 = 夹具缺件，不是产品病）").isEqualTo(1L);
    }

    @BeforeEach
    void fixture() {
        clean();
        MallMysqlContainer.update(
                "INSERT INTO pms_product (id, name, product_sn, price, stock, delete_status, publish_status, sub_title)"
                        + " VALUES (" + PRODUCT_ID + ", 'IT-trade-event-read', 'IT-SN-997001', 99.00, 50, 0, 1, 'it fixture')");
        insertUnpaidOrder(ORDER_H2, SKU_H2);
        insertUnpaidOrder(ORDER_EMPTY, SKU_EMPTY);
        insertUnpaidOrder(ORDER_PAID, SKU_PAID);
    }

    @AfterEach
    void tearDown() {
        clean();
        assertThat(MallMysqlContainer.scalarString("SELECT GROUP_CONCAT(id) FROM oms_order WHERE id >= 980000"))
                .as("本类不得在 98 万段以上留订单残留").isNull();
        assertThat(MallMysqlContainer.scalarString("SELECT GROUP_CONCAT(id) FROM pms_sku_stock WHERE id >= 980000"))
                .as("本类不得在 98 万段以上留 SKU 残留").isNull();
    }

    private static void clean() {
        MallMysqlContainer.update(
                "DELETE FROM ops_trade_event",
                "DELETE FROM oms_order_item WHERE order_id IN (" + ORDER_H2 + "," + ORDER_EMPTY + "," + ORDER_PAID + ")",
                "DELETE FROM oms_order WHERE id IN (" + ORDER_H2 + "," + ORDER_EMPTY + "," + ORDER_PAID + ")",
                "DELETE FROM pms_sku_stock WHERE id IN (" + SKU_H2 + "," + SKU_EMPTY + "," + SKU_PAID + ")",
                "DELETE FROM pms_product WHERE id = " + PRODUCT_ID,
                "DELETE FROM ums_member WHERE id = " + MEMBER_ID);
    }

    // ---------------------------------------------------------------- 判据

    @Test
    @DisplayName("R1 H2 转实：真入口发出验签失败的通知 ⇒ 只读口按 orderId 读出那一行（拒因在 payload 里）")
    void t5RejectedCallbackReadsBackThroughThePort() throws Exception {
        Map<String, String> tampered = new HashMap<>();
        tampered.put("out_trade_no", sn(ORDER_H2));
        tampered.put("trade_status", "TRADE_SUCCESS");
        tampered.put("total_amount", "198.00");
        tampered.put("sign", "not-a-real-signature");
        tampered.put("sign_type", "RSA2");

        assertThat(alipayService.notify(tampered))
                .as("前置：通知真发对了、且确实被拒（⛔ 没走到那一支的话，下面的非空无从谈起）")
                .isEqualTo("failure");
        assertThat(MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM ops_trade_event"
                + " WHERE order_sn = '" + sn(ORDER_H2) + "' AND order_id IS NULL"))
                .as("前置：被拒那一行确实在库里，且 order_id 是 NULL（这才是要靠 order_sn 解析的原因）")
                .isEqualTo(1L);

        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .param("orderId", String.valueOf(ORDER_H2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].event_type").value(TradeEventType.PAY_CALLBACK_REJECTED.code()))
                .andExpect(jsonPath("$.data[0].source").value("alipay-notify"))
                .andExpect(jsonPath("$.data[0].order_sn").value(sn(ORDER_H2)))
                .andExpect(jsonPath("$.data[0].payload.stage").value("sign"))
                .andExpect(jsonPath("$.data[0].schema_version").value("v1"))
                // 🔴 portal 的 ObjectMapper 是 Include.NON_NULL（config/JacksonConfig.java:29）⇒ published_at
                //    恒 NULL 在 JSON 里的表现是**这个键整条消失**（同族先例 MemberPasswordGuardIT:251）。
                //    这条读数就是决策 D2「第一跳不投 MQ」在出口形状上的证据；relay 落地后它才会出现。
                .andExpect(jsonPath("$.data[0].published_at").doesNotExist());

        // 阳性对照（同一入口、另一个 orderId）：无事件的单必须读出空数组 ⇒ 上面那条非空不是「什么都返回一堆」
        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .param("orderId", String.valueOf(ORDER_EMPTY)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("R2 入账事件同样可读：paySuccess 那一次 ⇒ order.paid 一行、payload 是结构化 JSON（决策 D8）")
    void paidEventReadsBackAsStructuredJson() throws Exception {
        assertThat(portalOrderService.paySuccess(ORDER_PAID, 1, "dev-ops")).isEqualTo(1L);

        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .param("orderId", String.valueOf(ORDER_PAID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data[0].event_type").value(TradeEventType.ORDER_PAID.code()))
                .andExpect(jsonPath("$.data[0].source").value("dev-ops"))
                .andExpect(jsonPath("$.data[0].order_id").value((int) ORDER_PAID))
                .andExpect(jsonPath("$.data[0].payload.item_count").value(1))
                .andExpect(jsonPath("$.data[0].payload.pay_type").value(1))
                .andExpect(jsonPath("$.data[0].idempotency_key").value("order.paid:" + ORDER_PAID));
    }

    @Test
    @DisplayName("R3 双门之一（内部凭据）：缺 token / 错 token ⇒ 拒；带对 token ⇒ 200（同一请求三条读数）")
    void internalTokenGateRejectsMissingAndWrongToken() throws Exception {
        assertThat(alipayService.notify(rejectedParams(sn(ORDER_H2)))).isEqualTo("failure");

        int noToken = mockMvc.perform(get(PATH).param("orderId", String.valueOf(ORDER_H2)))
                .andReturn().getResponse().getStatus();
        assertThat(noToken).as("台账口不是裸口：缺 X-Mall-Internal-Token 必须被拒").isIn(401, 403);

        int wrongToken = mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", "wrong-token-7c")
                        .param("orderId", String.valueOf(ORDER_H2)))
                .andReturn().getResponse().getStatus();
        assertThat(wrongToken).as("错 token 同样要拒").isIn(401, 403);

        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .param("orderId", String.valueOf(ORDER_H2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    @Test
    @DisplayName("R4 双门之二（mall.ops.enabled）：门控声明在位 ⇒ 关档时整类不注册路由")
    void opsGateAnnotationIsDeclaredOnTheController() {
        org.springframework.boot.autoconfigure.condition.ConditionalOnProperty gate =
                com.dev.mall.portal.controller.InternalOpsTradeEventController.class
                        .getAnnotation(org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class);
        assertThat(gate).as("只读口必须挂 mall.ops.enabled 的 @ConditionalOnProperty（形制照 InternalOpsPayQueryController）")
                .isNotNull();
        assertThat(gate.name()).contains("mall.ops.enabled");
        assertThat(gate.havingValue()).isEqualTo("true");
        assertThat(gate.matchIfMissing()).isFalse();
    }

    @Test
    @DisplayName("R5 参数边界：缺 orderId ⇒ 400；limit 生效且按 id 倒序截断（诊断拿「最近 N 条」不拿全表）")
    void missingOrderIdIsRejectedAndLimitTruncates() throws Exception {
        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN))
                .andExpect(status().isBadRequest());

        for (int i = 1; i <= 3; i++) {
            MallMysqlContainer.update("INSERT INTO ops_trade_event (event_type, source, order_id, order_sn,"
                    + " schema_version, payload, idempotency_key) VALUES ('order.paid', 'dev-ops', " + ORDER_PAID
                    + ", '" + sn(ORDER_PAID) + "', 'v1', '{\"seq\":" + i + "}', 'order.paid:read-limit-" + i + "')");
        }
        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .param("orderId", String.valueOf(ORDER_PAID)).param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].payload.seq").value(3))
                .andExpect(jsonPath("$.data[1].payload.seq").value(2));

        // limit 上界（照 T-29/D33 那族入参守卫的口径：越界要报错，不许静默少给）
        mockMvc.perform(get(PATH).header("X-Mall-Internal-Token", TOKEN)
                        .param("orderId", String.valueOf(ORDER_PAID)).param("limit", "500"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404));
    }

    // ---------------------------------------------------------------- 工装

    private static Map<String, String> rejectedParams(String outTradeNo) {
        Map<String, String> tampered = new HashMap<>();
        tampered.put("out_trade_no", outTradeNo);
        tampered.put("trade_status", "TRADE_SUCCESS");
        tampered.put("total_amount", "198.00");
        tampered.put("sign", "not-a-real-signature");
        tampered.put("sign_type", "RSA2");
        return tampered;
    }

    private static String sn(long orderId) {
        return "IT-RA-" + orderId;
    }

    private static void insertUnpaidOrder(long orderId, long skuId) {
        MallMysqlContainer.update(
                "INSERT INTO pms_sku_stock (id, product_id, sku_code, price, stock, lock_stock)"
                        + " VALUES (" + skuId + ", " + PRODUCT_ID + ", 'IT-SKU-" + skuId + "', 99.00, 50, 2)",
                "INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                        + " source_type, total_amount, pay_amount, confirm_status, delete_status,"
                        + " receiver_name, receiver_phone)"
                        + " VALUES (" + orderId + ", " + MEMBER_ID + ", '" + sn(orderId) + "', NOW(), 0, 0, 0,"
                        + " 1, 198.00, 198.00, 0, 0, 'IT name', '19900099700')",
                "INSERT INTO oms_order_item (id, order_id, order_sn, product_id, product_name, product_price,"
                        + " product_quantity, product_sku_id, product_sku_code)"
                        + " VALUES (" + (orderId * 10) + ", " + orderId + ", '" + sn(orderId) + "', " + PRODUCT_ID + ","
                        + " 'IT-trade-event-read', 99.00, 2, " + skuId + ", 'IT-SKU-" + skuId + "')");
    }
}
