package com.dev.mall.it;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.ops.observability.OpsObservabilityController;
import com.dev.mall.admin.ops.observability.OpsObservabilityRepository;
import com.dev.mall.admin.ops.observability.OpsObservabilityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L1b/L1d/L1f 读面判据（独立 MySQL 容器）：
 *
 * <ul>
 *   <li>order_sn 命中多条 ⇒ 409 + 候选，⛔ 不返回"最新一条"；</li>
 *   <li>时间线按来源顺序输出，耗时只连相邻阶段，倒挂标 clock_anomaly 且 duration=null；</li>
 *   <li>消息尝试与观察快照的原样字段（含 unknown/not_configured）不被包装成成功。</li>
 * </ul>
 */
@Tag("integration")
@DisplayName("L1b/d/f 可观测读面：唯一解析 / 时间线耗时 / 消息 / 观察")
class OpsObservabilityRwIT {

    private static final String SN_UNIQUE = "IT-L1B-UNIQUE-8001";
    private static final String SN_AMBIGUOUS = "IT-L1B-AMBIG-8002";
    private static final long ORDER_UNIQUE = 980_001L;
    private static final long ORDER_AMB_A = 980_002L;
    private static final long ORDER_AMB_B = 980_003L;

    private static JdbcTemplate jdbc;
    private static OpsObservabilityController controller;

    @BeforeAll
    static void setUp() {
        AdminItMiddleware.start();
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                AdminItMiddleware.jdbcUrl(), AdminItMiddleware.username(), AdminItMiddleware.password());
        jdbc = new JdbcTemplate(dataSource);
        controller = new OpsObservabilityController(new OpsObservabilityService(
                new OpsObservabilityRepository(dataSource, new ObjectMapper()), null, null));
    }

    /** 每个用例一套干净夹具：@AfterEach 会清场，放在 @BeforeAll 里只有第一条用例能看到数据。 */
    @BeforeEach
    void seed() {
        cleanup();
        jdbc.update("INSERT INTO oms_order (id, member_id, receiver_name, receiver_phone, order_sn, status,"
                + " delete_status, create_time) VALUES (?,?,?,?,?,0,0,NOW())", ORDER_UNIQUE, 1L, "it", "1", SN_UNIQUE);
        jdbc.update("INSERT INTO oms_order (id, member_id, receiver_name, receiver_phone, order_sn, status,"
                + " delete_status, create_time) VALUES (?,?,?,?,?,0,0,NOW())", ORDER_AMB_A, 1L, "it", "1", SN_AMBIGUOUS);
        jdbc.update("INSERT INTO oms_order (id, member_id, receiver_name, receiver_phone, order_sn, status,"
                + " delete_status, create_time) VALUES (?,?,?,?,?,0,0,NOW())", ORDER_AMB_B, 1L, "it", "1", SN_AMBIGUOUS);

        // 时间线：submit 业务时刻 10:01，stock_reserve 业务时刻 10:00（倒挂），但记录顺序正常
        fact("submit", ORDER_UNIQUE, SN_UNIQUE, "2026-10-24 10:01:00.000", "2026-10-24 10:01:01.000", "succeeded");
        fact("stock_reserve", ORDER_UNIQUE, SN_UNIQUE, "2026-10-24 10:00:59.000", "2026-10-24 10:01:02.000", "succeeded");
        fact("coupon_hold", ORDER_UNIQUE, SN_UNIQUE, "2026-10-24 10:01:03.000", "2026-10-24 10:01:03.000", "not_applicable");

        jdbc.update("INSERT INTO ops_message_attempt (attempt_id, message_id, business_key, event_type, stage,"
                + " delivery_attempt_id, order_id, state, reason, occurred_at, source)"
                + " VALUES (?,?,?,?,?,?,?,?,?,NOW(3),?)",
                "it-attempt-1", "mid-1", "order:" + ORDER_UNIQUE, "order.cancel.delay",
                "ack_sent", "delivery-1", ORDER_UNIQUE, "unknown",
                "auto-ack:broker-confirm-not-observed", "consumer");

        jdbc.update("INSERT INTO ops_observation_snapshot (observation_id, source, object_type, object_id,"
                + " order_id, observed_at, completeness, error_code, metrics, collector_version)"
                + " VALUES (?,?,?,?,?,NOW(3),?,?,?,?)",
                "it-obs-1", "rabbitmq", "queue", "mall.order.cancel", null,
                "not_configured", "NOT_CONFIGURED", null, "ops-observe/v1");
    }

    private static void fact(String stage, long orderId, String orderSn, String occurred, String observed, String state) {
        jdbc.update("INSERT INTO ops_trade_fact (fact_key, stage_code, flow_kind, object_type, object_id, order_id,"
                + " order_sn, state, occurred_at, observed_at, source, source_event_id, payload_redacted)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                "it:" + stage + ":" + orderId, stage, "normal", "order", String.valueOf(orderId),
                orderId, orderSn, state, occurred, observed, "it", "order:" + orderId, "{}");
    }

    @AfterEach
    void tearDown() {
        cleanup();
    }

    private static void cleanup() {
        jdbc.update("DELETE FROM ops_trade_fact WHERE order_id IN (?,?,?)", ORDER_UNIQUE, ORDER_AMB_A, ORDER_AMB_B);
        jdbc.update("DELETE FROM ops_message_attempt WHERE order_id = ?", ORDER_UNIQUE);
        jdbc.update("DELETE FROM ops_observation_snapshot WHERE observation_id = 'it-obs-1'");
        jdbc.update("DELETE FROM oms_order WHERE id IN (?,?,?)", ORDER_UNIQUE, ORDER_AMB_A, ORDER_AMB_B);
    }

    @Test
    void uniqueOrderSnResolvesWithoutGuessing() {
        CommonResult<Map<String, Object>> result = controller.resolve(SN_UNIQUE, null, null);
        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData().get("resolution")).isEqualTo("unique");
        assertThat(result.getData().get("order_id")).isEqualTo(String.valueOf(ORDER_UNIQUE));
    }

    @Test
    void ambiguousOrderSnReturns409WithCandidates() {
        CommonResult<Map<String, Object>> result = controller.resolve(SN_AMBIGUOUS, null, null);
        assertThat(result.getCode()).isEqualTo(409);
        assertThat(result.getData().get("resolution")).isEqualTo("ambiguous");
        assertThat(result.getData().get("order_id")).isNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) result.getData().get("candidates");
        assertThat(candidates).hasSize(2);
    }

    @Test
    void unknownOrderSnIsNotFound() {
        CommonResult<Map<String, Object>> result = controller.resolve("IT-NOT-FOUND-X", null, null);
        assertThat(result.getCode()).isEqualTo(404);
        assertThat(result.getData().get("resolution")).isEqualTo("not_found");
    }

    @Test
    void timelineFlagsClockAnomalyAndKeepsDurationsNull() {
        CommonResult<Map<String, Object>> result = controller.timeline(ORDER_UNIQUE, null, 100);
        assertThat(result.getCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> stages = (List<Map<String, Object>>) result.getData().get("stages");
        Map<String, Object> submit = stages.stream()
                .filter(row -> "submit".equals(row.get("stage_code"))).findFirst().orElseThrow();
        Map<String, Object> stock = stages.stream()
                .filter(row -> "stock_reserve".equals(row.get("stage_code"))).findFirst().orElseThrow();
        // submit 的下一阶段（stock_reserve）业务时刻更早 ⇒ 倒挂：duration=null，anomaly=true
        assertThat(submit.get("clock_anomaly")).isEqualTo(true);
        assertThat(submit.get("duration_seconds")).isNull();
        // stock_reserve -> coupon_hold：2026-10-24 10:00:59 -> 10:01:03 = 4 秒
        assertThat(stock.get("duration_seconds")).isEqualTo(4.0);
        Map<String, Object> coupon = stages.stream()
                .filter(row -> "coupon_hold".equals(row.get("stage_code"))).findFirst().orElseThrow();
        assertThat(coupon.get("state")).isEqualTo("not_applicable");
        assertThat(coupon.get("duration_seconds")).isNull();   // 最后一个阶段：缺端
    }

    @Test
    void timelineFiltersByFlowKind() {
        // 另种一条 flow_kind=aftersale 的事实：带筛选时只能看到对应流的行（拆库后这条用来咬 flow_kind 条件）
        jdbc.update("INSERT INTO ops_trade_fact (fact_key, stage_code, flow_kind, object_type, object_id, order_id,"
                + " order_sn, state, occurred_at, observed_at, source, source_event_id, payload_redacted)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                "it:refund:" + ORDER_UNIQUE, "refund_apply", "aftersale", "order", String.valueOf(ORDER_UNIQUE),
                ORDER_UNIQUE, SN_UNIQUE, "succeeded", "2026-10-24 10:02:00.000", "2026-10-24 10:02:01.000",
                "it", "order:" + ORDER_UNIQUE, "{}");

        CommonResult<Map<String, Object>> normal = controller.timeline(ORDER_UNIQUE, "normal", 100);
        assertThat(normal.getCode()).isEqualTo(200);
        assertThat(normal.getData().get("flow_kind")).isEqualTo("normal");
        assertThat(stagesOf(normal)).hasSize(3);
        assertThat(stagesOf(normal)).extracting(row -> row.get("flow_kind")).containsOnly("normal");

        CommonResult<Map<String, Object>> aftersale = controller.timeline(ORDER_UNIQUE, "aftersale", 100);
        assertThat(aftersale.getCode()).isEqualTo(200);
        assertThat(aftersale.getData().get("flow_kind")).isEqualTo("aftersale");
        assertThat(stagesOf(aftersale)).hasSize(1);
        assertThat(stagesOf(aftersale).get(0).get("stage_code")).isEqualTo("refund_apply");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> stagesOf(CommonResult<Map<String, Object>> result) {
        return (List<Map<String, Object>>) result.getData().get("stages");
    }

    @Test
    void messagesKeepUnknownAckHonest() {
        CommonResult<Map<String, Object>> result = controller.messages(ORDER_UNIQUE, null, 100);
        assertThat(result.getCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) result.getData().get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("stage")).isEqualTo("ack_sent");
        assertThat(items.get(0).get("state")).isEqualTo("unknown");
        assertThat(String.valueOf(items.get(0).get("reason"))).contains("broker-confirm-not-observed");
    }

    @Test
    void observationsKeepNotConfiguredSeparateFromZero() {
        CommonResult<Map<String, Object>> result = controller.observations("rabbitmq", null, 100);
        assertThat(result.getCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) result.getData().get("items");
        assertThat(items).isNotEmpty();
        assertThat(items.get(0).get("completeness")).isEqualTo("not_configured");
        assertThat(items.get(0).get("error_code")).isEqualTo("NOT_CONFIGURED");
        assertThat(items.get(0).get("metrics")).isNull();
    }
}
