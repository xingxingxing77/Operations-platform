package com.dev.mall.it;

import com.dev.mall.admin.ops.repair.OpsPreconditionEvaluator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 执行期前置复验 7 动作 × 三态（R1，18 格）：夹具直插业务行，直调 evaluator，不起 HTTP。
 *
 * <p>只建本类用到的 6 张表（不灌全库），SQL 与 evaluator 的只读口径逐字对应；
 * 每个动作 3 格（PROCEED / NOOP / STALE），另有 2 格钉"目标键按动作解析"。
 */
@Tag("integration")
@DisplayName("R1 执行期前置复验：6 动作 × 3 态 + 目标键解析")
class OpsPreconditionEvaluatorIT {

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mall")
            .withUsername("mall_it")
            .withPassword("mall_it");

    private static DriverManagerDataSource dataSource;
    private static OpsPreconditionEvaluator evaluator;
    private static boolean startedContainer;

    /** 外部库逃生门：Testcontainers 不可用时用 `IT_MYSQL_URL` 指向手工起的 MySQL。 */
    private static final String EXTERNAL_URL = System.getenv("IT_MYSQL_URL");

    @BeforeAll
    static void provision() throws Exception {
        if (EXTERNAL_URL != null && !EXTERNAL_URL.isBlank()) {
            dataSource = new DriverManagerDataSource(EXTERNAL_URL,
                    System.getenv("IT_MYSQL_USER"), System.getenv("IT_MYSQL_PASSWORD"));
        } else {
            MYSQL.start();
            startedContainer = true;
            dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        }
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE oms_order (id BIGINT PRIMARY KEY, status INT, delete_status INT,"
                    + " payment_time DATETIME NULL, confirm_status INT DEFAULT 0, receive_time DATETIME NULL,"
                    + " pay_amount DECIMAL(10,2))");
            st.execute("CREATE TABLE oms_order_item (id BIGINT PRIMARY KEY AUTO_INCREMENT, order_id BIGINT,"
                    + " product_sku_id BIGINT, product_quantity INT)");
            st.execute("CREATE TABLE pms_sku_stock (id BIGINT PRIMARY KEY, stock INT, lock_stock INT)");
            st.execute("CREATE TABLE oms_order_return_apply (id BIGINT PRIMARY KEY, order_id BIGINT, status INT,"
                    + " refund_status INT DEFAULT 0, refund_trade_no VARCHAR(64) NULL, company_no VARCHAR(64) NULL)");
            st.execute("CREATE TABLE ops_repair_plan (id BIGINT PRIMARY KEY, action VARCHAR(64))");
            st.execute("CREATE TABLE ops_repair_execution (id BIGINT PRIMARY KEY, plan_id BIGINT,"
                    + " order_id BIGINT, status INT)");
        }
        evaluator = new OpsPreconditionEvaluator(dataSource);
    }

    @AfterAll
    static void teardown() {
        if (startedContainer && MYSQL.isRunning()) {
            MYSQL.stop();
        }
    }

    @BeforeEach
    void clean() throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            for (String table : new String[]{"ops_repair_execution", "ops_repair_plan", "oms_order_item",
                    "oms_order_return_apply", "pms_sku_stock", "oms_order"}) {
                st.execute("DELETE FROM " + table);
            }
        }
    }

    private static void insert(String sql, Object... args) throws SQLException {
        try (Connection c = dataSource.getConnection();
             java.sql.PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            ps.executeUpdate();
        }
    }

    private OpsPreconditionEvaluator.Kind kind(String action, Map<String, Object> plan) throws SQLException {
        return evaluator.evaluate(action, plan).kind();
    }

    @Test
    @DisplayName("close_paid_order：PROCEED / NOOP(status=4) / STALE(退款未终态)")
    void closePaidOrderThreeStates() throws Exception {
        insert("INSERT INTO oms_order (id,status,delete_status) VALUES (1,1,0)");
        insert("INSERT INTO oms_order_return_apply (id,order_id,status) VALUES (101,1,2)");
        insert("INSERT INTO ops_repair_plan (id,action) VALUES (1,'execute_approved_refund')");
        insert("INSERT INTO ops_repair_execution (id,plan_id,order_id,status) VALUES (1,1,101,4)");
        assertThat(kind("close_paid_order", Map.of("order_id_raw", "1", "expect_status_raw", "1")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.PROCEED);

        insert("UPDATE oms_order SET status=4 WHERE id=1");
        assertThat(kind("close_paid_order", Map.of("order_id_raw", "1", "expect_status_raw", "1")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.NOOP);

        insert("UPDATE oms_order SET status=1 WHERE id=1");
        insert("DELETE FROM ops_repair_execution");
        assertThat(kind("close_paid_order", Map.of("order_id_raw", "1", "expect_status_raw", "1")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.STALE);
    }

    @Test
    @DisplayName("reconcile_receive_status：PROCEED / NOOP / STALE")
    void receiveStatusThreeStates() throws Exception {
        insert("INSERT INTO oms_order (id,status,delete_status) VALUES (2,2,0)");
        assertThat(kind("reconcile_receive_status", Map.of("order_id_raw", "2")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.PROCEED);

        insert("UPDATE oms_order SET status=3, confirm_status=1, receive_time=NOW() WHERE id=2");
        assertThat(kind("reconcile_receive_status", Map.of("order_id_raw", "2")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.NOOP);

        insert("UPDATE oms_order SET status=1, confirm_status=0, receive_time=NULL WHERE id=2");
        assertThat(kind("reconcile_receive_status", Map.of("order_id_raw", "2")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.STALE);
    }

    @Test
    @DisplayName("reconcile_order_payment：PROCEED(status=0) / NOOP(status=1+payment_time) / STALE(status=2)")
    void orderPaymentThreeStates() throws Exception {
        insert("INSERT INTO oms_order (id,status,delete_status) VALUES (3,0,0)");
        assertThat(kind("reconcile_order_payment", Map.of("order_id_raw", "3")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.PROCEED);

        insert("UPDATE oms_order SET status=1, payment_time=NOW() WHERE id=3");
        assertThat(kind("reconcile_order_payment", Map.of("order_id_raw", "3")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.NOOP);

        insert("UPDATE oms_order SET status=2, payment_time=NOW() WHERE id=3");
        assertThat(kind("reconcile_order_payment", Map.of("order_id_raw", "3")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.STALE);
    }

    @Test
    @DisplayName("execute_approved_refund：PROCEED / NOOP(refund_status=1) / STALE(未审核)")
    void approvedRefundThreeStates() throws Exception {
        insert("INSERT INTO oms_order_return_apply (id,order_id,status,refund_status,company_no)"
                + " VALUES (11,3,2,0,'SF001')");
        assertThat(kind("execute_approved_refund", Map.of("apply_id_raw", "11")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.PROCEED);

        insert("UPDATE oms_order_return_apply SET refund_status=1, refund_trade_no='RF11-1' WHERE id=11");
        assertThat(kind("execute_approved_refund", Map.of("apply_id_raw", "11")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.NOOP);

        insert("UPDATE oms_order_return_apply SET status=1, refund_status=0, refund_trade_no=NULL WHERE id=11");
        assertThat(kind("execute_approved_refund", Map.of("apply_id_raw", "11")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.STALE);
    }

    @Test
    @DisplayName("handle_return_apply：PROCEED(status=0) / NOOP(status=1) / STALE(status=2)")
    void handleReturnThreeStates() throws Exception {
        insert("INSERT INTO oms_order_return_apply (id,order_id,status) VALUES (12,3,0)");
        assertThat(kind("handle_return_apply", Map.of("apply_id_raw", "12")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.PROCEED);

        insert("UPDATE oms_order_return_apply SET status=1 WHERE id=12");
        assertThat(kind("handle_return_apply", Map.of("apply_id_raw", "12")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.NOOP);

        insert("UPDATE oms_order_return_apply SET status=2 WHERE id=12");
        assertThat(kind("handle_return_apply", Map.of("apply_id_raw", "12")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.STALE);
    }

    @Test
    @DisplayName("reconcile_stock_lock_ledger：PROCEED(有偏差) / NOOP(账实相等) / STALE(证据行 98)")
    void stockLockLedgerThreeStates() throws Exception {
        insert("INSERT INTO pms_sku_stock (id,stock,lock_stock) VALUES (9901,10,5)");
        assertThat(kind("reconcile_stock_lock_ledger", Map.of("sku_id_raw", "9901")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.PROCEED);

        insert("UPDATE pms_sku_stock SET lock_stock=0 WHERE id=9901");
        assertThat(kind("reconcile_stock_lock_ledger", Map.of("sku_id_raw", "9901")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.NOOP);

        insert("INSERT INTO pms_sku_stock (id,stock,lock_stock) VALUES (98,10,-24)");
        assertThat(kind("reconcile_stock_lock_ledger", Map.of("sku_id_raw", "98")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.STALE);
    }

    @Test
    @DisplayName("reconcile_order_stock_delta：PROCEED(有偏差) / NOOP(已付款不占锁) / STALE(证据行)")
    void orderStockDeltaThreeStates() throws Exception {
        insert("INSERT INTO oms_order (id,status,delete_status) VALUES (4,0,0)");
        insert("INSERT INTO oms_order_item (order_id,product_sku_id,product_quantity) VALUES (4,9902,3)");
        insert("INSERT INTO pms_sku_stock (id,stock,lock_stock) VALUES (9902,10,0)");
        assertThat(kind("reconcile_order_stock_delta", Map.of("order_id_raw", "4")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.PROCEED);

        insert("UPDATE oms_order SET status=1 WHERE id=4");
        assertThat(kind("reconcile_order_stock_delta", Map.of("order_id_raw", "4")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.NOOP);

        insert("UPDATE oms_order SET status=0 WHERE id=4");
        insert("UPDATE oms_order_item SET product_sku_id=102 WHERE order_id=4");
        assertThat(kind("reconcile_order_stock_delta", Map.of("order_id_raw", "4")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.STALE);
    }

    @Test
    @DisplayName("目标键按动作解析：只有 apply_id / sku_id 时不再误判 STALE")
    void targetKeyIsResolvedPerAction() throws Exception {
        insert("INSERT INTO oms_order_return_apply (id,order_id,status) VALUES (13,5,0)");
        assertThat(kind("handle_return_apply", Map.of("apply_id_raw", "13")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.PROCEED);

        insert("INSERT INTO pms_sku_stock (id,stock,lock_stock) VALUES (9903,10,0)");
        assertThat(kind("reconcile_stock_lock_ledger", Map.of("sku_id_raw", "9903")))
                .isEqualTo(OpsPreconditionEvaluator.Kind.NOOP);

        assertThat(kind("handle_return_apply", Map.of("order_id_raw", "13")))
                .as("缺 apply_id 仍必须 STALE（不能拿 order_id 顶替）")
                .isEqualTo(OpsPreconditionEvaluator.Kind.STALE);
    }
}
