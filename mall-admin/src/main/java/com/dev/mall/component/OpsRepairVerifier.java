package com.dev.mall.component;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MallOps 独立验证器（M7，02 §4.1 不变量清单；场景 A 示范动作 reconcile_order_payment）。
 *
 * <p>🔴 只读不写：执行修复后<b>重读权威表</b>逐条核对不变量，定 {@code VERIFIED / FAILED / INCONCLUSIVE}；
 * &#x23EA; 不写任何表、&#x26D4; 不 import {@code OpsRepairGateway}/诊断类（卡 M7「本卡禁做」：Verifier 必须独立）。
 *
 * <p>有效判定集 = <b>V1 / V2 / V4 / V5 / V6</b>（V3 只采集不设门槛，v1.6 定稿）。
 * 读不到权威读数（SQL 异常）= <b>INCONCLUSIVE</b>（⇒ 上层转 ESCALATED，不自动重试）；&#x26D4; 把读不到当通过。
 *
 * <p>🟠 <b>V2 的通道对比</b>：02 §4.1 写「对比查单通道」，本机支付宝通道被刻意关闭（无凭据，local 桩），
 * 且验证器不跨服务调用 ⇒ 本实现把 V2 收窄为「{@code pay_type} 非空且属已知支付方式集」，通道事实对比留 🟠 可翻案
 * （恢复后第一条命令：接 `InternalOpsPayQueryController` 的 local 桩读数再接通道侧）。
 */
@Component
public class OpsRepairVerifier {

    public static final String VERIFIED = "VERIFIED";
    public static final String FAILED = "FAILED";
    public static final String INCONCLUSIVE = "INCONCLUSIVE";

    /** 已登记判定集的**动作名**（与 `OpsRepairGateway` 的执行器分派表同一份名单；未登记 ⇒ 不可确认）。 */
    public static final String ACTION_RECONCILE_ORDER_PAYMENT = "reconcile_order_payment";
    public static final String ACTION_RETURN_COUPON_BY_ORDER = "return_coupon_by_order";

    /** 单条不变量读数（{invariant_id, pass, actual}；与 execution.verify_result 的 JSON 形状对齐）。 */
    public static final class InvariantReading {
        public final String invariantId;
        public final String pass;
        public final Map<String, Object> actual;

        public InvariantReading(String invariantId, boolean pass, Map<String, Object> actual) {
            this.invariantId = invariantId;
            this.pass = pass ? "pass" : "fail";
            this.actual = actual;
        }
    }

    /** 验证结论 + 逐条读数。 */
    public static final class Result {
        public final String conclusion;
        public final List<InvariantReading> readings;

        public Result(String conclusion, List<InvariantReading> readings) {
            this.conclusion = conclusion;
            this.readings = readings;
        }

        public boolean isVerified() {
            return VERIFIED.equals(conclusion);
        }
    }

    /** 读数抓取缝：默认实现走 DataSource 裸 JDBC 只读；测试注入假件（&#x26D4; 不为测试改生产 SQL）。 */
    public interface Readings {
        Long orderStatus(long orderId) throws SQLException;

        Timestamp paymentTime(long orderId) throws SQLException;

        Integer payType(long orderId) throws SQLException;

        long activeRefundCount(long orderId) throws SQLException;

        long receiptCount(String idempotencyKey) throws SQLException;

        long auditCount(long executionId) throws SQLException;

        /** `return_coupon_by_order` 的 D1：该订单名下**仍未归还**的券行数（`use_status=1`）必须归零。 */
        long unreturnedCouponCount(long orderId) throws SQLException;
    }

    private final Readings readings;

    @Autowired
    public OpsRepairVerifier(DataSource dataSource) {
        this(new JdbcReadings(dataSource));
    }

    /** 供单测注入缝（包内可见语义：只换读数来源，不改判定逻辑）。 */
    public OpsRepairVerifier(Readings readings) {
        this.readings = readings;
    }

    /**
     * 验证一次执行是否真的把业务恢复（**按动作分派**；未登记判定集的动作 ⇒ {@code INCONCLUSIVE}，⛔ 不当作通过）。
     *
     * @param action         动作名（取自计划的 `action` / 执行行的冻结列，⛔ 不猜）
     * @param targetId       目标对象主键（订单动作 = `oms_order.id`；券动作 = 该订单 id）
     * @param executionId    执行记录主键（V6 审计核对用）
     * @param idempotencyKey execution 的幂等键 {@code {plan_id}:{action}:{attempt}}（V5 回执核对用）
     */
    public Result verifyForAction(String action, long targetId, long executionId, String idempotencyKey) {
        if (ACTION_RETURN_COUPON_BY_ORDER.equals(action)) {
            return verifyReturnCoupon(targetId, executionId);
        }
        if (ACTION_RECONCILE_ORDER_PAYMENT.equals(action)) {
            return verifyOrderPayment(targetId, executionId, idempotencyKey);
        }
        return new Result(INCONCLUSIVE, List.of());
    }

    /**
     * 验证一次订单支付修复（示范动作；**保留原签名** = 既有调用点与判据一处不改）。
     *
     * @param orderId        目标订单主键（不可变绑定，取自 execution）
     * @param executionId    执行记录主键（V6 审计核对用）
     * @param idempotencyKey execution 的幂等键 {@code {plan_id}:{action}:{attempt}}（V5 回执核对用）
     */
    public Result verify(long orderId, long executionId, String idempotencyKey) {
        return verifyOrderPayment(orderId, executionId, idempotencyKey);
    }

    /** 判定集 V1/V2/V4/V5/V6（订单支付修复）。 */
    private Result verifyOrderPayment(long orderId, long executionId, String idempotencyKey) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            // V1：订单已支付（status=1 且 payment_time 非空）
            Long status = readings.orderStatus(orderId);
            Timestamp paymentTime = readings.paymentTime(orderId);
            boolean v1 = status != null && status == 1L && paymentTime != null;
            Map<String, Object> v1a = new LinkedHashMap<>();
            v1a.put("status", status);
            v1a.put("payment_time", paymentTime == null ? null : paymentTime.toString());
            rs.add(new InvariantReading("V1", v1, v1a));

            // V2：支付方式与支付事实一致（本实现收窄为「pay_type 非空且属已知方式」；通道对比见类注释 🟠）
            Integer payType = readings.payType(orderId);
            boolean v2 = payType != null && (payType == 1 || payType == 2);
            Map<String, Object> v2a = new LinkedHashMap<>();
            v2a.put("pay_type", payType);
            rs.add(new InvariantReading("V2", v2, v2a));

            // V4：无新增进行中退款（refund_status=0 的行数为 0）
            long activeRefunds = readings.activeRefundCount(orderId);
            boolean v4 = activeRefunds == 0L;
            Map<String, Object> v4a = new LinkedHashMap<>();
            v4a.put("active_refunds", activeRefunds);
            rs.add(new InvariantReading("V4", v4, v4a));

            // V5：重复执行无副作用（本次幂等键恰有一条回执 = 本次已提交且无第二次副作用）
            long receipts = readings.receiptCount(idempotencyKey);
            boolean v5 = receipts == 1L;
            Map<String, Object> v5a = new LinkedHashMap<>();
            v5a.put("receipts", receipts);
            rs.add(new InvariantReading("V5", v5, v5a));

            // V6：操作留痕（本次执行的审计存在）
            long audits = readings.auditCount(executionId);
            boolean v6 = audits >= 1L;
            Map<String, Object> v6a = new LinkedHashMap<>();
            v6a.put("audits", audits);
            rs.add(new InvariantReading("V6", v6, v6a));

            boolean all = v1 && v2 && v4 && v5 && v6;
            return new Result(all ? VERIFIED : FAILED, rs);
        } catch (SQLException e) {
            // 读不到权威读数 ⇒ 不可确认（⇒ 上层转 ESCALATED；⛔ 不当作失败、也不当作通过）
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 判定集 D1/V6（券按订单归还，`return_coupon_by_order`，L1）。
     *
     * <p>D1 = 该订单名下**不再有** `use_status=1` 的券 —— 即「已核销券已回未使用态且 `order_id/order_sn` 已清」
     * （注册表 `verifier` 那一句的库侧可判形式）。⚠️ 如实标注边界：该动作**不写** `ops_reconcile_receipt`
     * （回执表的 `order_status_after` 是订单语义，⛔ 不为券动作编一个假值）⇒ 没有 V5 那种「本次副作用恰一次」
     * 的库侧凭据；幂等由「`use_status` 条件写」+ `ops_repair_execution` 的 `UNIQUE(plan_id)` 结构保证（IT 另证）。
     */
    private Result verifyReturnCoupon(long orderId, long executionId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            long unreturned = readings.unreturnedCouponCount(orderId);
            boolean d1 = unreturned == 0L;
            Map<String, Object> d1a = new LinkedHashMap<>();
            d1a.put("order_id", orderId);
            d1a.put("unreturned_coupons", unreturned);
            rs.add(new InvariantReading("D1", d1, d1a));

            long audits = readings.auditCount(executionId);
            boolean v6 = audits >= 1L;
            Map<String, Object> v6a = new LinkedHashMap<>();
            v6a.put("audits", audits);
            rs.add(new InvariantReading("V6", v6, v6a));

            return new Result(d1 && v6 ? VERIFIED : FAILED, rs);
        } catch (SQLException e) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /** 默认读数实现：ops_ 与 oms_ 表裸 JDBC 只读，值一律走占位符（形制照 OpsIncidentController）。 */
    static final class JdbcReadings implements Readings {

        private final DataSource dataSource;

        JdbcReadings(DataSource dataSource) {
            this.dataSource = dataSource;
        }

        @Override
        public Long orderStatus(long orderId) throws SQLException {
            Object v = scalar("SELECT status FROM oms_order WHERE id = ?", orderId);
            return v == null ? null : ((Number) v).longValue();
        }

        @Override
        public Timestamp paymentTime(long orderId) throws SQLException {
            Object v = scalar("SELECT payment_time FROM oms_order WHERE id = ?", orderId);
            if (v instanceof Timestamp) {
                return (Timestamp) v;
            }
            // 🔴 Connector/J 8 起 getObject() 对 DATETIME 一律返回 java.time.LocalDateTime（不再是 Timestamp）
            //    ⇒ 只认 Timestamp 会把「已支付」读成 payment_time=null、V1 恒 fail（MO-M7b-2b 首跑现证）。
            if (v instanceof java.time.LocalDateTime) {
                return Timestamp.valueOf((java.time.LocalDateTime) v);
            }
            return null;
        }

        @Override
        public Integer payType(long orderId) throws SQLException {
            Object v = scalar("SELECT pay_type FROM oms_order WHERE id = ?", orderId);
            return v == null ? null : ((Number) v).intValue();
        }

        @Override
        public long activeRefundCount(long orderId) throws SQLException {
            // refund_status 是 upgrade-payment.sql 后加的列（MBG 模型没有）⇒ 裸 JDBC 读（照 OpsTraceController）
            Object v = scalar("SELECT COUNT(*) FROM oms_order_return_apply WHERE order_id = ? AND refund_status = 0",
                    orderId);
            return v == null ? 0L : ((Number) v).longValue();
        }

        @Override
        public long receiptCount(String idempotencyKey) throws SQLException {
            Object v = scalar("SELECT COUNT(*) FROM ops_reconcile_receipt WHERE idempotency_key = ?",
                    idempotencyKey);
            return v == null ? 0L : ((Number) v).longValue();
        }

        @Override
        public long auditCount(long executionId) throws SQLException {
            // 执行链审计文法固定为 exec:{execution_id}:{phase}:{fence}（03 §3.6）⇒ 前缀匹配
            Object v = scalar("SELECT COUNT(*) FROM ops_audit_event WHERE event_key LIKE ?",
                    "exec:" + executionId + ":%");
            return v == null ? 0L : ((Number) v).longValue();
        }

        @Override
        public long unreturnedCouponCount(long orderId) throws SQLException {
            // `sms_coupon_history.order_id` 是 bigint（`mall.sql:1828`）⇒ 直接用主键等值
            Object v = scalar("SELECT COUNT(*) FROM sms_coupon_history WHERE order_id = ? AND use_status = 1", orderId);
            return v == null ? 0L : ((Number) v).longValue();
        }

        private Object scalar(String sql, Object... args) throws SQLException {
            try (Connection c = dataSource.getConnection();
                 PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getObject(1) : null;
                }
            }
        }
    }
}
