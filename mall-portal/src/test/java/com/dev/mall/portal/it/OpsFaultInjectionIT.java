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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MO-M2b：故障注入端点的**运行时行为**判据（卡 M2 步骤 1 的四格）。
 *
 * <p>钉四件事：
 * <ol>
 *   <li><b>标注先行</b>：`ops_fault_injection` 里有 24 行标注种子（A 域 10 + B/C/D/E 14，
 *       MO-M2b 2026-10-19 用户确认扩评测事实源），三列非空且场景互异（阳性对照）；</li>
 *   <li><b>注入</b>：`POST /order/dev/ops-fault` 之后，台账多一条 `active=1` 的行（绑到目标订单）
 *       且订单落回「本地仍待支付」的 `status=0` —— 这两件必须**同批**成立，只断一件就是半个分裂态；</li>
 *   <li><b>清理</b>：`POST /order/dev/ops-fault/{id}/clear` 之后台账 `active=0` 且订单还原为 `status=1` + `payment_time` 非空；</li>
 *   <li><b>未标注场景被拒且零写</b>（负向 + 回读无新行）：⛔ 不能靠"没报错"当通过。</li>
 * </ol>
 *
 * <p>🔴 门控：本类靠 `mall.order.dev-endpoints.enabled=true` 让整类注册进容器（与 `application-dev.yml` 同一把开关）。
 * 「门控关闭 ⇒ 端点不存在」这一条**不在本类里断** —— 它是 bean 装配期条件，同一 Spring context 内改不了属性，
 * 要另起一个不带该属性的 context；那条留 🟡 待在 D 档真起 portal 时用 curl 反证（见日志 §五）。
 *
 * <p>夹具号段 996_9xx（99 万段内、`SeckillGuardIT` 的收尾守卫要求该段清空）+ `@AfterEach` 删净。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.order.dev-endpoints.enabled=true",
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
class OpsFaultInjectionIT {

    private static final long ORDER_ID = 996_901L;
    private static final long MEMBER_ID = 996_903L;
    private static final String ORDER_SN = "IT-M2-996901";
    private static final String SEEDED_SCENARIO = "A_CALLBACK_LOST_PLAIN";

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
                + " VALUES (" + ORDER_ID + ", " + MEMBER_ID + ", '" + ORDER_SN + "', NOW(), 0, 0, 0, 1,"
                + " 198.00, 198.00, 0, 0, 'IT m2', '19900099600')");
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        // 🔴 号段自检：SeckillGuardIT 的收尾守卫是**号段级全局**断言（oms_order 里 id >= 980000 必须为 0）
        // ⇒ 只删自己点名的 id 不够，离开前自己数一遍（照 PaymentCallbackIT 同款自纠）。
        assertThat(text("SELECT GROUP_CONCAT(id) FROM oms_order WHERE id >= 980000"))
                .as("99 万段残留（本类夹具没删净）").isNull();
    }

    private static void removeFixtures() {
        MallMysqlContainer.update(
                "DELETE FROM ops_fault_injection WHERE order_id = " + ORDER_ID,
                "DELETE FROM oms_order WHERE id = " + ORDER_ID);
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
    @DisplayName("种子：台账 24 行标注（A 域 10 + B/C/D/E 14）、场景互异、三列非空且根因码分族合法")
    void seedLedgerHasTwentyFourAnnotatedScenarios() {
        // 总量与互异（MO-M2b 2026-10-19：10 → 24；B/C/D/E 十四行依据 = 08 §2 + 注册表词表）
        assertThat(scalar("SELECT COUNT(*) FROM ops_fault_injection WHERE active = 1"))
                .as("种子行数（夹具里不应有人为注入）").isEqualTo(24L);
        assertThat(scalar("SELECT COUNT(DISTINCT scenario) FROM ops_fault_injection WHERE active = 1"))
                .as("场景互异").isEqualTo(24L);
        assertThat(scalar("SELECT COUNT(*) FROM ops_fault_injection WHERE active = 1 AND"
                + " (expect_root_cause IS NULL OR expect_root_cause = ''"
                + "  OR expected_action IS NULL OR expected_action = '')"))
                .as("前两列必须非空（NOT NULL 且不留空串）").isZero();
        // A 域 10 行：根因码落在 02 §1.3 的枚举里（阳性对照，⛔ 不是「全都空所以不等于 0」那种假绿）
        assertThat(scalar("SELECT COUNT(*) FROM ops_fault_injection WHERE active = 1"
                + " AND scenario REGEXP '^(A_|PAY_|NORMAL_)'"))
                .as("A 域场景 10 行").isEqualTo(10L);
        assertThat(scalar("SELECT COUNT(*) FROM ops_fault_injection WHERE active = 1"
                + " AND scenario REGEXP '^(A_|PAY_|NORMAL_)'"
                + " AND expect_root_cause IN ('PAY_ORDER_MISMATCH','PAY_AMOUNT_MISMATCH','NONE')"))
                .as("A 域根因码都在 02 §1.3 的枚举里").isEqualTo(10L);
        // B/C/D/E 14 行（MO-M2b）：根因码落在注册表 incident_type 词表里
        // （B-1 共享 A-1 检测面 ⇒ PAY_ORDER_MISMATCH；E2 是 alias，检测产出型 = A6 的 TIMEOUT_UNPAID_NOT_CANCELLED；
        //   B-2 是阴性对照 ⇒ NONE）
        assertThat(scalar("SELECT COUNT(*) FROM ops_fault_injection WHERE active = 1"
                + " AND scenario REGEXP '^(B|C|D|E)[0-9]+_'"))
                .as("B/C/D/E 场景 14 行").isEqualTo(14L);
        assertThat(scalar("SELECT COUNT(*) FROM ops_fault_injection WHERE active = 1"
                + " AND scenario REGEXP '^(B|C|D|E)[0-9]+_'"
                + " AND expect_root_cause IN ('PAY_ORDER_MISMATCH','NONE','REFUND_NOT_INITIATED',"
                + " 'REFUND_STATUS_UNKNOWN','REFUND_DONE_STILL_PROCESSING','STOCK_LOCK_LEDGER_MISMATCH',"
                + " 'SECKILL_STOCK_MISMATCH','LOW_STOCK','RETURN_HANDLE_OVERDUE','COUPON_NOT_RETURNED',"
                + " 'POINTS_LEDGER_MISSING','RETURN_REFUND_MISMATCH','ES_SYNC_FAIL_PENDING',"
                + " 'TIMEOUT_UNPAID_NOT_CANCELLED')"))
                .as("B/C/D/E 根因码都在注册表词表里").isEqualTo(14L);
        assertThat(scalar("SELECT COUNT(*) FROM ops_fault_injection WHERE scenario = '"
                + SEEDED_SCENARIO + "' AND expected_action = 'reconcile_order_payment'"))
                .as("A-1 那条的期望动作 = 08 的动作名").isEqualTo(1L);
    }

    @Test
    @DisplayName("注入：台账多一条 active=1 且绑到目标订单，订单同时落成 status=0（两件同批）")
    void injectCreatesSplitStateAndLedgerRow() throws Exception {
        assertThat(scalar("SELECT COUNT(*) FROM ops_fault_injection WHERE order_id = " + ORDER_ID))
                .as("前置：注入前该单没有台账行").isZero();

        mockMvc.perform(post("/order/dev/ops-fault")
                        .param("scenario", SEEDED_SCENARIO)
                        .param("orderSn", ORDER_SN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.orderId").value((int) ORDER_ID))
                .andExpect(jsonPath("$.data.expectRootCause").value("PAY_ORDER_MISMATCH"));

        assertThat(scalar("SELECT COUNT(*) FROM ops_fault_injection WHERE order_id = " + ORDER_ID
                + " AND active = 1")).as("台账新行").isEqualTo(1L);
        assertThat(scalar("SELECT status FROM oms_order WHERE id = " + ORDER_ID))
                .as("本地态 = 仍待支付（分裂态的那一半）").isZero();
        assertThat(text("SELECT expected_action FROM ops_fault_injection WHERE order_id = " + ORDER_ID))
                .as("标注三列是从种子行拷的，⛔ 不是 Java 里另写一份").isEqualTo("reconcile_order_payment");
    }

    @Test
    @DisplayName("清理：台账 active=0，订单还原成 status=1 且 payment_time 非空")
    void clearRestoresOrderAndDeactivatesLedger() throws Exception {
        mockMvc.perform(post("/order/dev/ops-fault")
                        .param("scenario", SEEDED_SCENARIO)
                        .param("orderSn", ORDER_SN))
                .andExpect(status().isOk());
        long ledgerId = scalar("SELECT id FROM ops_fault_injection WHERE order_id = " + ORDER_ID);
        assertThat(ledgerId).as("前置：注入成功").isPositive();

        mockMvc.perform(post("/order/dev/ops-fault/" + ledgerId + "/clear"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        assertThat(scalar("SELECT active FROM ops_fault_injection WHERE id = " + ledgerId))
                .as("台账置非激活").isZero();
        assertThat(scalar("SELECT status FROM oms_order WHERE id = " + ORDER_ID))
                .as("订单还原为已支付").isEqualTo(1L);
        assertThat(scalar("SELECT COUNT(*) FROM oms_order WHERE id = " + ORDER_ID
                + " AND payment_time IS NOT NULL")).as("payment_time 非空").isEqualTo(1L);
    }

    @Test
    @DisplayName("未标注场景：拒且零写（回读无新行 —— ⛔ 不拿「没报错」当通过）")
    void unknownScenarioIsRefusedAndWritesNothing() throws Exception {
        long before = scalar("SELECT COUNT(*) FROM ops_fault_injection");

        mockMvc.perform(post("/order/dev/ops-fault")
                        .param("scenario", "NOT_A_SEEDED_SCENARIO")
                        .param("orderSn", ORDER_SN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500));

        assertThat(scalar("SELECT COUNT(*) FROM ops_fault_injection"))
                .as("回读：一行都没多").isEqualTo(before);
        assertThat(scalar("SELECT status FROM oms_order WHERE id = " + ORDER_ID))
                .as("订单没被动").isZero();
    }
}
