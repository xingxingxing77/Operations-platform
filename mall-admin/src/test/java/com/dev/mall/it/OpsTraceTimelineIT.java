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
 * 运维链路时间线接口 {@code GET /ops/orders/{orderSn}/timeline} 的集成测试。
 *
 * <p>覆盖三件事：
 * <ol>
 *   <li>聚合形状：响应五段（order/history/returns/incidents/executions）必须各自真实带出夹具数据对应的行，
 *       不允许"四段是空数组也算通过"；</li>
 *   <li>同号多行：{@code order_sn} 没有唯一约束，返回 409 与完整候选集，不自动选择订单；</li>
 *   <li>查无此单返回 404 与 ORDER_NOT_FOUND。</li>
 * </ol>
 *
 * <p>夹具使用 997_3xx 号段（与 {@code EsSyncFailLogIT} 一族同段隔离），每个用例前后清空相关五张表，
 * 结束后回读计数必须为零。第 2 条用例对 matched 回显的断言是关键判别点：接口若不再回显 matched，该用例必然失败。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.internal.token=it-m3c-trace-placeholder-not-a-secret",
        // 与 ActionRegistryIT 一致：启用 ops 接口就必须配置该密钥，缺失时要求显式失败（fail-loud）而不是静默放行。
        "mall.ops.repair.precheck-secret=it-m7b2b-precheck-secret-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // /ops/** 在 admin 登录守卫内，业务用例需要注入登录态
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
    @DisplayName("同号多单：409 + 全部候选，不自动选择最新订单")
    void duplicateOrderSnReturnsCandidatesWithoutSelectingAnOrder() throws Exception {
        seedOrder(ORDER_ID, 0);
        seedOrder(ORDER_ID_LATEST, 4);
        assertThat(scalar("SELECT COUNT(*) FROM oms_order WHERE order_sn='" + ORDER_SN + "'"))
                .as("前置：同一订单号确实对应两条记录").isEqualTo(2);

        mockMvc.perform(get("/ops/orders/" + ORDER_SN + "/timeline"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("ORDER_SN_AMBIGUOUS"))
                .andExpect(jsonPath("$.data.matched").value(2))
                .andExpect(jsonPath("$.data.order_sn").value(ORDER_SN))
                .andExpect(jsonPath("$.data.candidates.length()").value(2))
                .andExpect(jsonPath("$.data.candidates[*].order_id").value(
                        org.hamcrest.Matchers.containsInAnyOrder((int) ORDER_ID, (int) ORDER_ID_LATEST)))
                .andExpect(jsonPath("$.data.candidates[*].order_sn").value(
                        org.hamcrest.Matchers.contains(ORDER_SN, ORDER_SN)))
                .andExpect(jsonPath("$.data.order").doesNotExist());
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
