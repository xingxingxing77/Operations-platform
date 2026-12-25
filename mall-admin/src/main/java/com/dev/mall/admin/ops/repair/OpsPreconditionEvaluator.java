package com.dev.mall.admin.ops.repair;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;

/**
 * 执行期前置复验（P6-2）：在网关受理前重读业务行，回答三件事——
 * 前置仍成立（{@link Kind#PROCEED}）、目标态已一致（{@link Kind#NOOP}，零业务写）、
 * 旧前置已失效（{@link Kind#STALE}，409）。
 *
 * <p>支持集是登记事实：当前登记 7 个动作（2 个单表 CAS + 5 个 R1 扩面动作）；
 * 其余动作诚实返回 {@link Kind#UNSUPPORTED}，交回原有执行链，⛔ 不假装已复验。
 * 支持集由 {@code OpsPreconditionEvaluatorShapeTest} 双向钉死。
 *
 * <p><b>目标键按动作解析</b>（R1）：顺序与网关 {@code OpsRepairGateway#authorizeAndAccept}
 * 一致（order_id → sku_id → coupon_id → apply_id）；⛔ 不在分派前无条件要求 order_id，
 * 否则 apply_id / sku_id 动作一进来就误判 STALE。
 *
 * <p><b>三态语义</b>：PROCEED = 前置仍成立；NOOP = 目标态已一致、跳过执行器（验证器只验目标态
 * 不变量，不要求本次执行回执）；STALE = 旧前置已失效（409 + 计划转 STALE + 零写）。
 *
 * <p>本类只读：只发 SELECT，不写任何业务表。
 */
public class OpsPreconditionEvaluator {

    public static final String ACTION_CLOSE_PAID_ORDER = "close_paid_order";
    public static final String ACTION_RECEIVE_STATUS = "reconcile_receive_status";
    public static final String ACTION_EXECUTE_APPROVED_REFUND = "execute_approved_refund";
    public static final String ACTION_RECONCILE_ORDER_PAYMENT = "reconcile_order_payment";
    public static final String ACTION_RECONCILE_STOCK_LOCK_LEDGER = "reconcile_stock_lock_ledger";
    public static final String ACTION_RECONCILE_ORDER_STOCK_DELTA = "reconcile_order_stock_delta";
    public static final String ACTION_HANDLE_RETURN_APPLY = "handle_return_apply";

    /** 证据行：负 lock_stock 是一手证据，任何写动作都不许洗掉（与 portal CAS 同源）。 */
    private static final long EVIDENCE_SKU_A = 98L;
    private static final long EVIDENCE_SKU_B = 102L;

    /** 支持集（登记事实，扩集必须连着测试闸与各动作的判定语义一起改）。 */
    static final Set<String> SUPPORTED = Set.of(
            ACTION_CLOSE_PAID_ORDER, ACTION_RECEIVE_STATUS,
            ACTION_EXECUTE_APPROVED_REFUND, ACTION_RECONCILE_ORDER_PAYMENT,
            ACTION_RECONCILE_STOCK_LOCK_LEDGER, ACTION_RECONCILE_ORDER_STOCK_DELTA,
            ACTION_HANDLE_RETURN_APPLY);

    public enum Kind {
        /** 前置成立，按原链路继续执行。 */
        PROCEED,
        /** 目标态已一致：跳过执行器派发，零业务写。 */
        NOOP,
        /** 旧前置已失效：拒绝执行并让计划转 STALE。 */
        STALE,
        /** 未登记复验：如实降级，交回原有执行链。 */
        UNSUPPORTED
    }

    /** 复验结论；{@code noopResult} 只在 NOOP 时有值（沿用 portal 的既有结果词）。 */
    public static final class Evaluation {
        private final Kind kind;
        private final String action;
        private final String reason;
        private final String noopResult;

        private Evaluation(Kind kind, String action, String reason, String noopResult) {
            this.kind = kind;
            this.action = action;
            this.reason = reason;
            this.noopResult = noopResult;
        }

        private static Evaluation of(Kind kind, String action, String reason, String noopResult) {
            return new Evaluation(kind, action, reason, noopResult);
        }

        public Kind kind() {
            return kind;
        }

        public String action() {
            return action;
        }

        public String reason() {
            return reason;
        }

        public String noopResult() {
            return noopResult;
        }

        public boolean isNoop() {
            return kind == Kind.NOOP;
        }

        public boolean isStale() {
            return kind == Kind.STALE;
        }
    }

    private final DataSource dataSource;

    public OpsPreconditionEvaluator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 重读业务行并给出结论。数据库读失败按 SQLException 上抛（失败关闭：不执行不确定的修复）。
     */
    public Evaluation evaluate(String action, Map<String, Object> plan) throws SQLException {
        if (!SUPPORTED.contains(action)) {
            return Evaluation.of(Kind.UNSUPPORTED, action, "该动作未登记执行期前置复验（支持集 7/14）", null);
        }
        switch (action) {
            case ACTION_CLOSE_PAID_ORDER: {
                Long orderId = target(plan, "order_id_raw");
                return orderId == null
                        ? Evaluation.of(Kind.STALE, action, "计划缺合法 order_id", null)
                        : evaluateClose(action, plan, orderId);
            }
            case ACTION_RECEIVE_STATUS: {
                Long orderId = target(plan, "order_id_raw");
                return orderId == null
                        ? Evaluation.of(Kind.STALE, action, "计划缺合法 order_id", null)
                        : evaluateReceive(action, orderId);
            }
            case ACTION_RECONCILE_ORDER_PAYMENT: {
                Long orderId = target(plan, "order_id_raw");
                return orderId == null
                        ? Evaluation.of(Kind.STALE, action, "计划缺合法 order_id", null)
                        : evaluatePayment(action, orderId);
            }
            case ACTION_RECONCILE_ORDER_STOCK_DELTA: {
                Long orderId = target(plan, "order_id_raw");
                return orderId == null
                        ? Evaluation.of(Kind.STALE, action, "计划缺合法 order_id", null)
                        : evaluateOrderStockDelta(action, orderId);
            }
            case ACTION_EXECUTE_APPROVED_REFUND: {
                Long applyId = target(plan, "apply_id_raw");
                return applyId == null
                        ? Evaluation.of(Kind.STALE, action, "计划缺合法 apply_id", null)
                        : evaluateRefundApply(action, applyId);
            }
            case ACTION_HANDLE_RETURN_APPLY: {
                Long applyId = target(plan, "apply_id_raw");
                return applyId == null
                        ? Evaluation.of(Kind.STALE, action, "计划缺合法 apply_id", null)
                        : evaluateHandleReturn(action, applyId);
            }
            case ACTION_RECONCILE_STOCK_LOCK_LEDGER: {
                Long skuId = target(plan, "sku_id_raw");
                return skuId == null
                        ? Evaluation.of(Kind.STALE, action, "计划缺合法 sku_id", null)
                        : evaluateStockLock(action, skuId);
            }
            default:
                return Evaluation.of(Kind.UNSUPPORTED, action, "该动作未登记执行期前置复验（支持集 7/14）", null);
        }
    }

    /** 目标键解析：与网关 authorizeAndAccept 的取键顺序一致，只认正整数。 */
    private static Long target(Map<String, Object> plan, String key) {
        Long value = parseLong(plan.get(key));
        return value == null || value <= 0 ? null : value;
    }

    private Evaluation evaluateClose(String action, Map<String, Object> plan, long orderId) throws SQLException {
        Integer expectStatus = parseInteger(plan.get("expect_status_raw"));
        if (expectStatus == null || (expectStatus != 1 && expectStatus != 2)) {
            return Evaluation.of(Kind.STALE, action,
                    "计划缺合法 expect_status（只接受 1 待发货 / 2 已发货）", null);
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT status, delete_status FROM oms_order WHERE id = ?")) {
            ps.setLong(1, orderId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Evaluation.of(Kind.STALE, action, "订单不存在：order_id=" + orderId, null);
                }
                int status = rs.getInt("status");
                int deleteStatus = rs.getInt("delete_status");
                if (deleteStatus != 0) {
                    return Evaluation.of(Kind.STALE, action, "订单已软删：order_id=" + orderId, null);
                }
                if (status == 4) {
                    return Evaluation.of(Kind.NOOP, action,
                            "订单已是关闭态 status=4（目标态已一致，零业务写）", "IDEMPOTENT_SKIP");
                }
                if (status != expectStatus) {
                    return Evaluation.of(Kind.STALE, action,
                            "订单状态已漂移：期望 expect_status=" + expectStatus + "，实际 status=" + status, null);
                }
                long verifiedRefunds = countVerifiedRefundExecutions(c, orderId);
                if (verifiedRefunds == 0L) {
                    return Evaluation.of(Kind.STALE, action,
                            "REFUND_NOT_TERMINAL：同订单没有已 VERIFIED 的退款执行", null);
                }
                return Evaluation.of(Kind.PROCEED, action, "订单存在且 status=" + status, null);
            }
        }
    }

    private Evaluation evaluateReceive(String action, long orderId) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT status, confirm_status, receive_time, IFNULL(delete_status, 0) AS delete_status"
                             + " FROM oms_order WHERE id = ?")) {
            ps.setLong(1, orderId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Evaluation.of(Kind.STALE, action, "订单不存在：order_id=" + orderId, null);
                }
                int status = rs.getInt("status");
                int confirmStatus = rs.getInt("confirm_status");
                Object receiveTime = rs.getObject("receive_time");
                int deleteStatus = rs.getInt("delete_status");
                if (deleteStatus != 0) {
                    return Evaluation.of(Kind.STALE, action, "订单已软删：order_id=" + orderId, null);
                }
                if (status == 3 && confirmStatus == 1 && receiveTime != null) {
                    return Evaluation.of(Kind.NOOP, action,
                            "订单已处于收货完成态（status=3, confirm_status=1, receive_time 非空；零业务写）",
                            "ALREADY_CONSISTENT");
                }
                if (status != 2) {
                    return Evaluation.of(Kind.STALE, action,
                            "订单非「已发货」（status=" + status + "），收货修复只认 status=2", null);
                }
                return Evaluation.of(Kind.PROCEED, action, "订单已发货 status=2", null);
            }
        }
    }

    /** 支付修复：只认 status=0 可执行；status=1 且 payment_time 非空 = 已入账（与验证器 V1 同口径）。 */
    private Evaluation evaluatePayment(String action, long orderId) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT status, IFNULL(delete_status, 0) AS delete_status, payment_time"
                             + " FROM oms_order WHERE id = ?")) {
            ps.setLong(1, orderId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Evaluation.of(Kind.STALE, action, "订单不存在：order_id=" + orderId, null);
                }
                int status = rs.getInt("status");
                int deleteStatus = rs.getInt("delete_status");
                Object paymentTime = rs.getObject("payment_time");
                if (deleteStatus != 0) {
                    return Evaluation.of(Kind.STALE, action, "订单已软删：order_id=" + orderId, null);
                }
                if (status == 1 && paymentTime != null) {
                    return Evaluation.of(Kind.NOOP, action,
                            "订单已入账（status=1 且 payment_time 非空；零业务写）", "ALREADY_CONSISTENT");
                }
                if (status == 0) {
                    return Evaluation.of(Kind.PROCEED, action, "订单待付款 status=0", null);
                }
                return Evaluation.of(Kind.STALE, action,
                        "订单状态不允许支付修复：status=" + status + "（只接受待付款 0）", null);
            }
        }
    }

    /** 退款执行：status=2 才可退；refund_status=1 已是目标态；refund_trade_no 非空但未成功 = 处理中/未知。 */
    private Evaluation evaluateRefundApply(String action, long applyId) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT status, IFNULL(refund_status, 0) AS refund_status,"
                             + " refund_trade_no, company_no FROM oms_order_return_apply WHERE id = ?")) {
            ps.setLong(1, applyId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Evaluation.of(Kind.STALE, action, "退货申请不存在：apply_id=" + applyId, null);
                }
                int status = rs.getInt("status");
                int refundStatus = rs.getInt("refund_status");
                String refundTradeNo = rs.getString("refund_trade_no");
                String companyNo = rs.getString("company_no");
                if (status != 2) {
                    return Evaluation.of(Kind.STALE, action,
                            "退货申请状态不允许退款：status=" + status + "（注册表只接受 2 已完成审核）", null);
                }
                if (refundStatus == 1) {
                    return Evaluation.of(Kind.NOOP, action,
                            "退款已完成（refund_status=1；零业务写）", "ALREADY_CONSISTENT");
                }
                if (refundTradeNo != null && !refundTradeNo.isBlank()) {
                    return Evaluation.of(Kind.STALE, action,
                            "幂等闸已抢占但退款未成功（refund_trade_no 非空、refund_status="
                                    + refundStatus + "，⛔ 不得重复提交）", null);
                }
                if (companyNo == null || companyNo.isBlank()) {
                    return Evaluation.of(Kind.STALE, action, "退货物流单号为空，不能退款", null);
                }
                return Evaluation.of(Kind.PROCEED, action, "申请已完成审核且可退款", null);
            }
        }
    }

    /** 处理退货申请：status=0 待处理；status=1 = 已被处理（目标态一致）。 */
    private Evaluation evaluateHandleReturn(String action, long applyId) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT status FROM oms_order_return_apply WHERE id = ?")) {
            ps.setLong(1, applyId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Evaluation.of(Kind.STALE, action, "退货申请不存在：apply_id=" + applyId, null);
                }
                int status = rs.getInt("status");
                if (status == 0) {
                    return Evaluation.of(Kind.PROCEED, action, "退货申请待处理 status=0", null);
                }
                if (status == 1) {
                    return Evaluation.of(Kind.NOOP, action,
                            "退货申请已在退货中（status=1，已被处理；零业务写）", "ALREADY_CONSISTENT");
                }
                return Evaluation.of(Kind.STALE, action,
                        "退货申请已终态：status=" + status + "（只接受待处理 0）", null);
            }
        }
    }

    /** 库存锁账：目标是 sku 行；现锁量等于独立复算的 Σ在途 = 目标态已一致。 */
    private Evaluation evaluateStockLock(String action, long skuId) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            Integer lockStock = lockStock(c, skuId);
            if (lockStock == null) {
                return Evaluation.of(Kind.STALE, action, "库存行不存在：sku_id=" + skuId, null);
            }
            if (skuId == EVIDENCE_SKU_A || skuId == EVIDENCE_SKU_B) {
                return Evaluation.of(Kind.STALE, action,
                        "命中证据行 sku_id=" + skuId + "（⛔ 任何写动作都不许触碰）", null);
            }
            long inflight = inflightQuantity(c, skuId);
            if (lockStock.longValue() == inflight) {
                return Evaluation.of(Kind.NOOP, action,
                        "锁定账已一致（lock_stock=" + lockStock + " == Σ在途=" + inflight + "；零业务写）",
                        "ALREADY_CONSISTENT");
            }
            return Evaluation.of(Kind.PROCEED, action,
                    "锁定账存在偏差（lock_stock=" + lockStock + "，Σ在途=" + inflight + "）", null);
        }
    }

    /** 订单库存偏差：全单全有或全无；任一 sku 的锁定账与 Σ在途不等即 PROCEED。 */
    private Evaluation evaluateOrderStockDelta(String action, long orderId) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT o.status AS order_status, IFNULL(o.delete_status, 0) AS order_delete_status,"
                             + " i.product_sku_id AS sku_id"
                             + " FROM oms_order o LEFT JOIN oms_order_item i ON i.order_id = o.id"
                             + " WHERE o.id = ? ORDER BY i.product_sku_id")) {
            ps.setLong(1, orderId);
            boolean orderExists = false;
            java.util.Set<Long> skuIds = new java.util.LinkedHashSet<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    orderExists = true;
                    long skuId = rs.getLong("sku_id");
                    if (!rs.wasNull()) {
                        skuIds.add(skuId);
                    }
                }
            }
            if (!orderExists) {
                return Evaluation.of(Kind.STALE, action, "订单不存在：order_id=" + orderId, null);
            }
            if (skuIds.isEmpty()) {
                return Evaluation.of(Kind.STALE, action, "订单没有商品行，无法复算：order_id=" + orderId, null);
            }
            if (skuIds.contains(EVIDENCE_SKU_A) || skuIds.contains(EVIDENCE_SKU_B)) {
                return Evaluation.of(Kind.STALE, action,
                        "订单涉及证据行 98/102，整单拒绝复算", null);
            }
            boolean drift = false;
            for (Long skuId : skuIds) {
                Integer lockStock = lockStock(c, skuId);
                if (lockStock == null) {
                    return Evaluation.of(Kind.STALE, action, "库存行不存在：sku_id=" + skuId, null);
                }
                if (lockStock.longValue() != inflightQuantity(c, skuId)) {
                    drift = true;
                }
            }
            if (!drift) {
                return Evaluation.of(Kind.NOOP, action,
                        "全单锁定账已一致（偏差 0；零业务写）", "ALREADY_CONSISTENT");
            }
            return Evaluation.of(Kind.PROCEED, action, "全单存在锁定账偏差", null);
        }
    }

    private static Integer lockStock(Connection c, long skuId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT IFNULL(lock_stock, 0) AS lock_stock FROM pms_sku_stock WHERE id = ?")) {
            ps.setLong(1, skuId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt("lock_stock") : null;
            }
        }
    }

    /** 独立复算 Σ在途：与验证器 stockInflight 同源（未付款且未软删才占锁）。 */
    private static long inflightQuantity(Connection c, long skuId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT IFNULL(SUM(i.product_quantity), 0) FROM oms_order_item i"
                        + " JOIN oms_order o ON o.id = i.order_id"
                        + " WHERE o.status = 0 AND IFNULL(o.delete_status, 0) = 0"
                        + " AND i.product_sku_id = ?")) {
            ps.setLong(1, skuId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    /** 同订单已 VERIFIED 的退款式执行条数（执行表 order_id 对退款动作存 apply_id）。 */
    private static long countVerifiedRefundExecutions(Connection c, long orderId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) FROM ops_repair_execution e"
                        + " JOIN ops_repair_plan p ON p.id = e.plan_id"
                        + " WHERE p.action = ? AND e.status = 4"
                        + " AND e.order_id IN (SELECT id FROM oms_order_return_apply WHERE order_id = ?)")) {
            ps.setString(1, ACTION_EXECUTE_APPROVED_REFUND);
            ps.setLong(2, orderId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static Long parseLong(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Integer parseInteger(Object raw) {
        Long value = parseLong(raw);
        return value == null ? null : value.intValue();
    }
}
