package com.dev.mall.portal.it;

import com.dev.mall.portal.ops.component.MessageAttemptRecorder;
import com.dev.mall.portal.ops.component.TradeFactRecorder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Date;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L1b/L1d 写入器的真库判据（独立 MySQL 容器）。
 *
 * <p>四条性质都是"mock 测不出来"的：
 * <ol>
 *   <li>同一 fact_key 重放只留一行（唯一键 + DuplicateKey 吞掉）；</li>
 *   <li>事实加入调用方事务 ⇒ 外层回滚后事实不在了（同事务承诺）；</li>
 *   <li>消息尝试走 REQUIRES_NEW ⇒ 外层业务回滚后尝试仍在（"失败发生过"不随回滚消失）；</li>
 *   <li>开关关闭时零写入（默认 false，业务行为不变）。</li>
 * </ol>
 */
@Tag("integration")
@DisplayName("L1b/L1d 事实与消息尝试写入器：幂等 / 同事务 / 独立事务 / 开关")
class TradeFactRecorderIT {

    private static final String SN = "IT-L1B-9001";

    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static DataSourceTransactionManager txManager;

    @BeforeAll
    static void setUp() {
        MallMysqlContainer.ensureSchemaLoaded();
        dataSource = new DriverManagerDataSource(MallMysqlContainer.jdbcUrl(),
                MallMysqlContainer.username(), MallMysqlContainer.password());
        jdbc = new JdbcTemplate(dataSource);
        txManager = new DataSourceTransactionManager(dataSource);
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM ops_trade_fact WHERE order_sn = ?", SN);
        jdbc.update("DELETE FROM ops_message_attempt WHERE business_key = ?", "order:it-l1d");
    }

    private TradeFactRecorder recorder(boolean enabled) {
        return new TradeFactRecorder(dataSource, enabled);
    }

    @Test
    void duplicateFactKeyLeavesExactlyOneRow() {
        TradeFactRecorder recorder = recorder(true);
        Map<String, Object> payload = TradeFactRecorder.payload("pay_amount", "99.00");
        recorder.recordOrderStage("submit", TradeFactRecorder.FLOW_NORMAL, 9001L, SN,
                "it-correlation", TradeFactRecorder.STATE_SUCCEEDED, new Date(),
                TradeFactRecorder.SOURCE_ORDER_SUBMIT, payload);
        // 同一阶段/订单/来源事件重放（如崩溃后重试）——⛔ 第二条不能变成新的"事实"
        recorder.recordOrderStage("submit", TradeFactRecorder.FLOW_NORMAL, 9001L, SN,
                "it-correlation", TradeFactRecorder.STATE_SUCCEEDED, new Date(),
                TradeFactRecorder.SOURCE_ORDER_SUBMIT, payload);

        Long rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ops_trade_fact WHERE order_sn = ? AND stage_code = 'submit'",
                Long.class, SN);
        assertThat(rows).isEqualTo(1);
        String state = jdbc.queryForObject(
                "SELECT state FROM ops_trade_fact WHERE order_sn = ? AND stage_code = 'submit'",
                String.class, SN);
        assertThat(state).isEqualTo("succeeded");
    }

    @Test
    void factRollsBackWithBusinessTransaction() {
        TradeFactRecorder recorder = recorder(true);
        TransactionTemplate tx = new TransactionTemplate(txManager);
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            recorder.recordOrderStage("payment_posted", TradeFactRecorder.FLOW_NORMAL, 9002L, SN,
                    "it-correlation", TradeFactRecorder.STATE_SUCCEEDED, new Date(),
                    "alipay-notify", TradeFactRecorder.payload("pay_type", 1));
            throw new IllegalStateException("business rolled back");
        })).isInstanceOf(IllegalStateException.class);

        Long rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ops_trade_fact WHERE order_sn = ?", Long.class, SN);
        assertThat(rows).as("事实与业务同回滚").isZero();
    }

    @Test
    void messageAttemptSurvivesBusinessRollback() {
        MessageAttemptRecorder recorder = new MessageAttemptRecorder(dataSource, txManager, true);
        TransactionTemplate tx = new TransactionTemplate(txManager);
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            recorder.record(MessageAttemptRecorder.Attempt
                    .of("order.cancel.delay", MessageAttemptRecorder.STAGE_BUSINESS_ROLLBACK,
                            MessageAttemptRecorder.SOURCE_CONSUMER)
                    .withMessage("mid-it", "order:it-l1d", 9003L)
                    .withDelivery("delivery-it", false)
                    .state(MessageAttemptRecorder.STATE_FAILED, "handler-error:IllegalStateException"));
            throw new IllegalStateException("business rolled back");
        })).isInstanceOf(IllegalStateException.class);

        Long rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ops_message_attempt WHERE business_key = ?", Long.class, "order:it-l1d");
        assertThat(rows).as("尝试证据用 REQUIRES_NEW，业务回滚不影响").isEqualTo(1);
        String stage = jdbc.queryForObject(
                "SELECT stage FROM ops_message_attempt WHERE business_key = ?", String.class, "order:it-l1d");
        assertThat(stage).isEqualTo("business_rollback");
    }

    @Test
    void disabledRecorderWritesNothing() {
        recorder(false).recordOrderStage("submit", TradeFactRecorder.FLOW_NORMAL, 9004L, SN,
                "it-correlation", TradeFactRecorder.STATE_SUCCEEDED, new Date(),
                TradeFactRecorder.SOURCE_ORDER_SUBMIT, TradeFactRecorder.payload("x", 1));
        Long rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ops_trade_fact WHERE order_sn = ?", Long.class, SN);
        assertThat(rows).isZero();
    }
}
