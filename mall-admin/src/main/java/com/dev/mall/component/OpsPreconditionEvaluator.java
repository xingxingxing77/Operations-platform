package com.dev.mall.component;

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
 * <p>支持集是登记事实：首版只登记两个单表 CAS 动作（与 P6-1 dry-run 同一对）；
 * 其余动作诚实返回 {@link Kind#UNSUPPORTED}，交回原有执行链，⛔ 不假装已复验。
 * 支持集由 {@code OpsPreconditionEvaluatorShapeTest} 双向钉死。
 *
 * <p>本类只读：只发 SELECT，不写任何业务表。
 */
public class OpsPreconditionEvaluator {

    public static final String ACTION_CLOSE_PAID_ORDER = "close_paid_order";
    public static final String ACTION_RECEIVE_STATUS = "reconcile_receive_status";

    /** 支持集（登记事实，扩集必须连着测试闸与各动作的判定语义一起改）。 */
    static final Set<String> SUPPORTED = Set.of(ACTION_CLOSE_PAID_ORDER, ACTION_RECEIVE_STATUS);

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
            return Evaluation.of(Kind.UNSUPPORTED, action, "该动作未登记执行期前置复验（支持集 2/14）", null);
        }
        Long orderId = parseLong(plan.get("order_id_raw"));
        if (orderId == null || orderId <= 0) {
            return Evaluation.of(Kind.STALE, action, "计划缺合法 order_id", null);
        }
        if (ACTION_CLOSE_PAID_ORDER.equals(action)) {
            return evaluateClose(action, plan, orderId);
        }
        return evaluateReceive(action, orderId);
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
