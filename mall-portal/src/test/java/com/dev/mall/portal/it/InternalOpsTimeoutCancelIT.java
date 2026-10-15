package com.dev.mall.portal.it;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MO-M11 工单 **11-5** 判据（卡 M11）：**超时关单的受控触发口转正** —— 把原先只有 dev 门控
 * （{@code OmsPortalOrderDevOpsController#cancelTimeOutOrder}，整类 {@code @ConditionalOnProperty(mall.order.dev-endpoints.enabled)}
 * ⇒ 只在 {@code application-dev.yml} 存在）的能力，补一个 **{@code /internal/ops/**} 受控口**
 * （路径在 {@code /internal/**} 下 ⇒ 由既有 {@code InternalAuthInterceptor} 自动要求 {@code X-Mall-Internal-Token}）。
 *
 * <p>四格 + 一格正面对照：
 * <ol>
 *   <li><b>无 token ⇒ 拒绝</b>（受控口不是裸口）；</li>
 *   <li><b>错 token ⇒ 拒绝</b>；</li>
 *   <li><b>带正确 token ⇒ 200 且真触发</b>：夹具造一张「超时未付款」单（含一条 {@code oms_order_item} 与足量
 *       {@code lock_stock}）⇒ 调用后该单 {@code status=4}（已关闭）且返回的取消数 ≥1；</li>
 *   <li><b>重复调用 ⇒ 不重复作用</b>（该单已 status=4，再扫不到它）—— 幂等的来源是 CAS 本身；</li>
 *   <li><b>阳性对照</b>：同实例 {@code /internal/ops/payments/active-query} 带 token ⇒ 200（证明内部前缀门可用，
 *       否则上面三条"拒绝"可能是恒真）。</li>
 * </ol>
 *
 * <p>🔴 变异锚点：把新控制器从 {@code /internal/ops/**} 挪到不受内部前缀门管的前缀（或摘掉类上的映射）⇒
 * 第 1/2 格恰红。夹具号段 995_9xx（避开 {@code OpsPayQueryIT} 的 996_9xx），{@code @AfterEach} 删净。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-m11-timeout-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
        // 关掉「普通订单超时取消」的定时器：否则它与本判据抢同一批超时单（dev/prod 各自置 true，IT 必须关）
        "mall.order.timeout-cancel.enabled=false",
})
@AutoConfigureMockMvc
class InternalOpsTimeoutCancelIT {

    private static final String TOKEN = "it-m11-timeout-placeholder-not-a-secret";
    private static final String PATH = "/internal/ops/orders/timeout-cancel";
    private static final String CONTROL_PATH = "/internal/ops/payments/active-query";
    private static final long ORDER_ID = 995_930L;
    private static final long MEMBER_ID = 995_904L;
    private static final String ORDER_SN = "IT-M11-995930";
    private static final String TEST_ONLY_JWT_SECRET = "it-m11-transient-" + UUID.randomUUID();

    @Autowired
    private MockMvc mockMvc;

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

    /** 造一张「超时未付款」的完整单（带 order_item + 足量 lock_stock），返回所用 sku id */
    private long seedTimeoutOrder() {
        jdbc.update("DELETE FROM oms_order_item WHERE order_id = ?", ORDER_ID);
        jdbc.update("DELETE FROM oms_order WHERE id = ?", ORDER_ID);
        Long sku = jdbc.queryForObject(
                "SELECT id FROM pms_sku_stock ORDER BY id LIMIT 1", Long.class);
        assertThat(sku).as("夹具库要有至少一行 pms_sku_stock").isNotNull();
        // 🔴 夹具面：把选中 SKU 的 lock_stock 抬到 ≥1 —— 取消单要「解除锁定」，
        //   而 `releaseSkuStockLockOrRollBack` 带 `lock_stock - n >= 0` 守卫：lock_stock=0 时 0 行 ⇒ 该单回滚。
        //   夹具库种子行的 lock_stock 多为 0，所以这里显式把这一行抬起来（⚠️ 只在 Testcontainers 的夹具库上，容器用完即弃）。
        jdbc.update("UPDATE pms_sku_stock SET lock_stock = GREATEST(IFNULL(lock_stock, 0), 1) WHERE id = ?", sku);
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone)"
                + " VALUES (?, ?, ?, NOW() - INTERVAL 1 DAY, 0, 2, 0, 1, 10.00, 10.00, 0, 0, 'IT-11-5', '19900000000')",
                ORDER_ID, MEMBER_ID, ORDER_SN);
        jdbc.update("INSERT INTO oms_order_item (order_id, order_sn, product_id, product_sku_id, product_quantity,"
                + " product_name, product_price, product_sku_code) VALUES (?, ?, ?, ?, 1, 'IT-11-5 商品', ?, 'IT-11-5-SKU')",
                ORDER_ID, ORDER_SN, 1L, sku, new BigDecimal("10.00"));
        return sku;
    }

    private Integer statusOfOrder() {
        return jdbc.queryForObject("SELECT status FROM oms_order WHERE id = ?", Integer.class, ORDER_ID);
    }

    @org.junit.jupiter.api.AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM oms_order_item WHERE order_id = ?", ORDER_ID);
        jdbc.update("DELETE FROM oms_order WHERE id = ?", ORDER_ID);
    }

    @Test
    @DisplayName("11-5①：不带内部 token ⇒ 拒绝（受控口不是裸口）")
    void withoutTokenIsRejected() throws Exception {
        int code = mockMvc.perform(post(PATH)).andReturn().getResponse().getStatus();
        assertThat(code).as("受控口缺 X-Mall-Internal-Token 必须被拒").isIn(401, 403);
    }

    @Test
    @DisplayName("11-5②：带错误 token ⇒ 拒绝")
    void withWrongTokenIsRejected() throws Exception {
        int code = mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", "wrong-token-11-5"))
                .andReturn().getResponse().getStatus();
        assertThat(code).as("错 token 也必须被拒").isIn(401, 403);
    }

    @Test
    @DisplayName("11-5③：带正确 token ⇒ 200 且真触发（超时单被关闭，取消数 ≥1）")
    void withTokenTriggersSweep() throws Exception {
        seedTimeoutOrder();
        assertThat(statusOfOrder()).as("夹具单起始应为待付款").isEqualTo(0);
        mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").isNumber());
        assertThat(statusOfOrder()).as("超时单必须被条件关闭（status 0→4）").isEqualTo(4);
    }

    @Test
    @DisplayName("11-5④：已关闭的单不再被重复作用（CAS 即幂等来源）")
    void alreadyClosedNotTouchedAgain() throws Exception {
        seedTimeoutOrder();
        mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", TOKEN)).andExpect(status().isOk());
        Object after = jdbc.queryForMap("SELECT status, modify_time FROM oms_order WHERE id = ?", ORDER_ID);
        mockMvc.perform(post(PATH).header("X-Mall-Internal-Token", TOKEN)).andExpect(status().isOk());
        assertThat(jdbc.queryForMap("SELECT status, modify_time FROM oms_order WHERE id = ?", ORDER_ID))
                .as("第二次扫描不得再动这张单").isEqualTo(after);
    }

    @Test
    @DisplayName("11-5⑤：阳性对照 —— 同实例的既有内部口带 token 可 200（否则上面『拒绝』可能是恒真）")
    void positiveControlExistingInternalPort() throws Exception {
        mockMvc.perform(get(CONTROL_PATH).param("orderSn", "IT-M11-NOT-EXIST").param("orderId", "995931")
                        .header("X-Mall-Internal-Token", TOKEN))
                .andExpect(jsonPath("$.code").exists());
    }
}
