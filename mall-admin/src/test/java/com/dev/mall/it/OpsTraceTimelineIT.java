package com.dev.mall.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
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
 * MO-M3c：链路时间线口（04 §A5）的**运行时行为**判据（卡 M3 步骤 6 的三发）。
 *
 * <p>三件事：
 * <ol>
 *   <li><b>聚合形状</b>：五段齐（order/history/returns/incidents/executions）——每段都得真的把对上的那一行带出来，
 *       ⛔ 不是"四个空数组也算过"；</li>
 *   <li><b>命中多条取最新并回显 matched</b>：`order_sn` 无唯一键 ⇒ 同号两行时 matched=2 且 order 段是最新那条
 *       （id 最大）——这是 v1.5「修复/诊断上下文一律以 order_id 定位」的界面侧依据；</li>
 *   <li><b>查无 ⇒ 404</b>（ORDER_NOT_FOUND）。</li>
 * </ol>
 *
 * <p>夹具号段 997_3xx（99.7 万段，同 `EsSyncFailLogIT` 族）；`@AfterEach` 五表删净 + 回读为零。
 * 🔴 变异锚点（批级刀）：摘 `matched` 回显 ⇒ 第 2 格恰红。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-m3c-trace-placeholder-not-a-secret",
        // 🔴 MO-M7b-2b：同 ActionRegistryIT——开门 ops 就必须给网关的 fail-loud 密钥。
        "mall.ops.repair.precheck-secret=it-m7b2b-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // 业务判据要带登录态（/ops/** 在 admin 登录守卫内）
class OpsTraceTimelineIT {

    private static final long ORDER_ID = 997_301L;
    private static final long ORDER_ID_LATEST = 997_302L;
    private static final long HISTORY_ID = 997_303L;
    private static final long RETURN_ID = 997_304L;
    private static final long EXECUTION_PLAN_ID = 997_305L;
    private static final String ORDER_SN = "IT-M3C-TRACE-997301";
    private static final String INCIDENT_NO = "INC-ITM3C-" + UUID.randomUUID().toString().substring(0, 8);

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
    }

    @BeforeEach
    void fixtures() {
        removeFixtures();
    }

    @AfterEach
    void tearDown() {
        removeFixtures();
        assertThat(scalar("SELECT COUNT(*) FROM ops_incident WHERE order_id IN ("
                + ORDER_ID + "," + ORDER_ID_LATEST + ")")).as("ops_incident 残留").isZero();
        assertThat(scalar("SELECT COUNT(*) FROM oms_order WHERE id IN ("
                + ORDER_ID + "," + ORDER_ID_LATEST + ")")).as("oms_order 残留").isZero();
    }

    private static void removeFixtures() {
        update("DELETE FROM ops_repair_execution WHERE order_id IN (" + ORDER_ID + "," + ORDER_ID_LATEST + ")",
                "DELETE FROM ops_incident WHERE order_id IN (" + ORDER_ID + "," + ORDER_ID_LATEST + ")",
                "DELETE FROM oms_order_return_apply WHERE order_id IN (" + ORDER_ID + "," + ORDER_ID_LATEST + ")",
                "DELETE FROM oms_order_operate_history WHERE order_id IN (" + ORDER_ID + "," + ORDER_ID_LATEST + ")",
                "DELETE FROM oms_order WHERE id IN (" + ORDER_ID + "," + ORDER_ID_LATEST + ")");
    }

    private static void seedOrder(long id, int status) {
        update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                + " source_type, total_amount, pay_amount, confirm_status, delete_status,"
                + " receiver_name, receiver_phone)"
                + " VALUES (" + id + ", 997399, '" + ORDER_SN + "', NOW(), " + status + ", 1, 0, 1,"
                + " 66.00, 66.00, 0, 0, 'IT m3c', '19900099700')");
    }

    private static void seedExtras() {
        update("INSERT INTO oms_order_operate_history (id, order_id, operate_man, create_time, order_status, note)"
                        + " VALUES (" + HISTORY_ID + ", " + ORDER_ID + ", 'it-m3c', NOW(), 0, 'IT 下单')",
                "INSERT INTO oms_order_return_apply (id, order_id, order_sn, status, create_time, return_amount)"
                        + " VALUES (" + RETURN_ID + ", " + ORDER_ID + ", '" + ORDER_SN + "', 1, NOW(), 10.00)",
                "INSERT INTO ops_incident (incident_no, fingerprint, type, severity, status, order_id, order_sn,"
                        + " title, detected_at, last_seen_at, detect_count) VALUES ('" + INCIDENT_NO + "',"
                        + " 'A1:" + ORDER_ID + ":oms_order', 'PAY_ORDER_MISMATCH', 2, 1, " + ORDER_ID + ", '"
                        + ORDER_SN + "', 'IT 时间线夹具事件', NOW(), NOW(), 1)",
                "INSERT INTO ops_repair_execution (plan_id, plan_version, order_id, action, params_digest,"
                        + " params_snapshot, idempotency_key, precheck_result)"
                        + " VALUES (" + EXECUTION_PLAN_ID + ", 1, " + ORDER_ID + ", 'reconcile_order_payment',"
                        + " REPEAT('a', 64), '{}', '" + EXECUTION_PLAN_ID + ":reconcile_order_payment:1', '{}')");
    }

    private static void update(String... sqls) {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            for (String sql : sqls) {
                s.executeUpdate(sql);
            }
        } catch (Exception e) {
            throw new IllegalStateException("夹具写失败: " + e.getMessage(), e);
        }
    }

    private static long scalar(String sql) {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1L;
        } catch (Exception e) {
            throw new IllegalStateException("探针查询失败: " + sql, e);
        }
    }

    @Test
    @DisplayName("聚合形状：五段齐 —— 每段都带出对上的那一行（⛔ 不许四个空数组也算过）")
    void timelineAggregatesAllFiveSections() throws Exception {
        seedOrder(ORDER_ID, 0);
        seedExtras();

        mockMvc.perform(get("/ops/orders/" + ORDER_SN + "/timeline"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.matched").value(1))
                .andExpect(jsonPath("$.data.order.order_id").value((int) ORDER_ID))
                .andExpect(jsonPath("$.data.order.order_sn").value(ORDER_SN))
                .andExpect(jsonPath("$.data.history.length()").value(1))
                .andExpect(jsonPath("$.data.history[0].operate_man").value("it-m3c"))
                .andExpect(jsonPath("$.data.returns.length()").value(1))
                .andExpect(jsonPath("$.data.returns[0].id").value((int) RETURN_ID))
                .andExpect(jsonPath("$.data.incidents.length()").value(1))
                .andExpect(jsonPath("$.data.incidents[0].incident_no").value(INCIDENT_NO))
                .andExpect(jsonPath("$.data.executions.length()").value(1))
                .andExpect(jsonPath("$.data.executions[0].action").value("reconcile_order_payment"));
    }

    @Test
    @DisplayName("命中多条：matched 回显 2 且 order 段取最新（id 最大）")
    void matchedEchoesDuplicatesAndLatestWins() throws Exception {
        seedOrder(ORDER_ID, 0);
        seedOrder(ORDER_ID_LATEST, 4); // 同号更新的那行（已关）——它必须成为 order 段

        mockMvc.perform(get("/ops/orders/" + ORDER_SN + "/timeline"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.matched").value(2))
                .andExpect(jsonPath("$.data.order.order_id").value((int) ORDER_ID_LATEST))
                .andExpect(jsonPath("$.data.order.status").value(4));
    }

    @Test
    @DisplayName("查无此单：404 ORDER_NOT_FOUND")
    void unknownOrderSnReads404() throws Exception {
        mockMvc.perform(get("/ops/orders/IT-M3C-NO-SUCH/timeline"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ORDER_NOT_FOUND")));
    }
}
