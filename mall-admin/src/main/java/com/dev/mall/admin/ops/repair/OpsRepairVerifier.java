package com.dev.mall.admin.ops.repair;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.constant.SeckillKeyUtil;
import com.dev.mall.admin.shared.client.SearchIndexClient;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 修复执行结果的独立验证器：执行修复后重新读取权威表，逐项核对业务状态，
 * 给出 {@code VERIFIED}（已恢复）、{@code FAILED}（未通过）或 {@code INCONCLUSIVE}（读不到权威数据，无法确认）。
 *
 * <p>本类只读：不写任何表，也不依赖修复执行器与诊断类，避免用执行侧的实现去证明执行结果。
 * 读不到数据（SQL 或 Redis 异常）一律记 {@code INCONCLUSIVE}，由上层转 ESCALATED，不自动重试，
 * 既不当通过也不当失败。
 *
 * <p>订单支付动作核对 V1 / V2 / V4 / V5 四项；V6（审计行存在）只随结果记录，不参与判定，
 * 因为该审计行由执行入口在受理时必写，读数恒为真。V2 只检查支付方式字段非空且属于已知方式（1、2），
 * 不查询第三方支付通道的实际结果：本验证器不跨服务查询支付通道。
 */
@Component
public class OpsRepairVerifier {

    public static final String VERIFIED = "VERIFIED";
    public static final String FAILED = "FAILED";
    public static final String INCONCLUSIVE = "INCONCLUSIVE";

    /** 已支持的动作名，必须与修复执行器的分派表一致；未在此登记的动作会得到 INCONCLUSIVE，而不是通过。 */
    public static final String ACTION_RECONCILE_ORDER_PAYMENT = "reconcile_order_payment";
    public static final String ACTION_RETURN_COUPON_BY_ORDER = "return_coupon_by_order";

    /**
     * 随每条结果一起写入 verify_result 的说明：V6（本次执行的审计行存在）不参与判定。
     *
     * <p>原因：审计行 exec:{executionId}:attempt:0 由执行入口在受理时必然写入，验证总在其后发生，
     * 因此该读数恒为真，把它当门槛等于没有门槛。本次执行与结果的对应关系靠各动作自己的业务读数
     * （V1/V2/V4/V5、D1、E1/E2、S1、W1 等）确认。
     */
    private static final String V6_NOTE_KEY = "verdict";
    private static final String V6_NOTE_TEXT = "不参与判定（受理审计恒存在；本次绑定靠该动作自己的业务读数）";

    public static final String ACTION_RECONCILE_SECKILL_STOCK = "reconcile_seckill_stock";
    public static final String ACTION_REPLAY_ES_SYNC_FAILURE = "replay_es_sync_failure";
    public static final String ACTION_RUN_TIMEOUT_CANCEL_SWEEP = "run_timeout_cancel_sweep";
    /** 关闭已支付订单（close_paid_order），校验项 C1：订单 status=4。 */
    public static final String ACTION_CLOSE_PAID_ORDER = "close_paid_order";
    /**
     * 修复库存锁定账（reconcile_stock_lock_ledger），
     * 校验项 L1（lock_stock 等于在途量）与 E（证据行未被改动）。
     */
    public static final String ACTION_RECONCILE_STOCK_LOCK_LEDGER = "reconcile_stock_lock_ledger";

    public static final String ACTION_RECONCILE_ORDER_STOCK_DELTA = "reconcile_order_stock_delta";

    /** 修复收货状态（reconcile_receive_status），校验项 R1 / R2。 */
    public static final String ACTION_RECEIVE_STATUS = "reconcile_receive_status";
    /**
     * 修复券配额（reconcile_coupon_quota）。
     *
     * <p>必须同时实现执行侧与验证侧：动作真的把券数据改对、而验证器缺少对应分支时，会落到默认的
     * INCONCLUSIVE，上层随即把计划标记为需要人工处理（ESCALATED）。执行成功与验证认可缺一不可。
     */
    public static final String ACTION_RECONCILE_COUPON_QUOTA = "reconcile_coupon_quota";
    /** 恢复订单可见性（restore_order_visibility）。 */
    public static final String ACTION_RESTORE_ORDER_VISIBILITY = "restore_order_visibility";
    /** 处理退货申请（handle_return_apply），把确认退货状态从 0 改为 1。 */
    public static final String ACTION_HANDLE_RETURN_APPLY = "handle_return_apply";
    /** 对账退款结果（reconcile_refund_status），把支付通道的权威结果回填到申请单。 */
    public static final String ACTION_RECONCILE_REFUND_STATUS = "reconcile_refund_status";
    /** 执行已批准的退款（execute_approved_refund）；当前使用本地模拟实现，真实退款通道未启用。 */
    public static final String ACTION_EXECUTE_APPROVED_REFUND = "execute_approved_refund";
    /**
     * 证据行：sku 98 与 102 的 lock_stock 是早期库存扣减缺少校验时留下的实测值，
     * 校验项 E 固定核对这两个数，不得被修改。
     */
    static final long EVIDENCE_SKU_A = 98L;
    static final int EVIDENCE_LOCK_A = -24;
    static final long EVIDENCE_SKU_B = 102L;
    static final int EVIDENCE_LOCK_B = -8;

    /** 单条校验读数：编号、是否通过、实际值；字段结构与 execution.verify_result 的 JSON 一致。 */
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

    /** 读数来源：默认实现用 JDBC 只读查询；测试可注入替身，不必为测试修改生产 SQL。 */
    public interface Readings {
        Long orderStatus(long orderId) throws SQLException;

        Timestamp paymentTime(long orderId) throws SQLException;

        Integer payType(long orderId) throws SQLException;

        long activeRefundCount(long orderId) throws SQLException;

        long receiptCount(String idempotencyKey) throws SQLException;

        long auditCount(long executionId) throws SQLException;

        /** 该订单名下仍未归还的已核销券行数（use_status=1），修复后应归零。 */
        long unreturnedCouponCount(long orderId) throws SQLException;

        /**
         * 券模板的 count、receive_count 以及 sms_coupon_history 行数。
         * 模板行不存在返回 {@code null}，表示无法确认，不能理解为“已经修好”。
         */
        java.util.Map<String, Object> couponQuotaState(long couponId) throws SQLException;

        /**
         * 订单的 delete_status 与 status。订单不存在返回 {@code null}，表示无法确认。
         */
        java.util.Map<String, Object> orderVisibilityState(long orderId) throws SQLException;

        /**
         * 退货申请单的 status、handle_man、return_amount，以及所属订单的 pay_amount（用于独立复核金额上限）。
         * 申请单不存在返回 {@code null}，表示无法确认。
         */
        java.util.Map<String, Object> returnApplyState(long applyId) throws SQLException;

        /**
         * 申请单的 refund_status 与 refund_trade_no。申请单不存在返回 {@code null}，表示无法确认。
         */
        java.util.Map<String, Object> refundStatusState(long applyId) throws SQLException;

        /**
         * 申请单的 refund_status 与 order_id（券回退按订单核对）。
         * 申请单不存在返回 {@code null}，表示无法确认。
         */
        java.util.Map<String, Object> refundExecutionState(long applyId) throws SQLException;

        /**
         * Redis 中该场次商品的剩余量。键不存在或值不是数字时返回 {@code null}。
         * 键名由 {@code SeckillKeyUtil.stock(namespace, sessionId, productId)} 统一生成，各处不得自行拼接。
         */
        Integer seckillRedisRemaining(long seckillGoodsId) throws Exception;

        /**
         * 数据库侧的应然剩余量 = 场次可售量 − 未取消的已购量，规则与后台的只读对账接口一致。
         * 由本类独立重算，不复用后台 DAO，避免两边共用同一份 SQL 一起出错。
         */
        Integer seckillDbRemaining(long seckillGoodsId) throws SQLException;

        /** 本次动作留下的对账审计行数（oms_seckill_stock_audit，mode=RECONCILE）。 */
        long seckillReconcileAuditCount(long seckillGoodsId) throws SQLException;

        /**
         * ES 同步失败记录中仍处于 PENDING 的条数，只统计本次执行开始之前
         * （create_time ≤ 执行行 create_time）产生的那批。
         *
         * <p>不能统计全表：执行之后新产生的失败记录会把结果永久压成“未清零”，而那与本次动作无关。
         */
        long esSyncPendingCount(long executionId) throws SQLException;

        /**
         * 本次执行窗口内被标记为已解决的 ES 同步商品 id。
         * replay_time 以执行行 create_time 为起点并放宽 5 秒，避免 DATETIME(0) 的秒截断。
         */
        List<Long> esSyncResolvedProductIds(long executionId) throws SQLException;

        /**
         * 给定 id 中在 ES 里确实存在文档的那些，通过 mall-search 的只读接口
         * {@code GET /internal/esProduct/exists} 查询。
         *
         * <p>接口没有返回成功结果时抛异常，由上层记为无法确认；不能把“查不到”当成“ES 里没有”。
         */
        Set<Long> esExistingDocIds(List<Long> ids) throws Exception;

        /**
         * 本次执行行的 create_time。执行行在扫描之前写入，所以以它为界取到的“应超时未关”订单
         * 必然是实际扫描集合的子集，不会因为之后新到期的订单而误报。
         */
        Timestamp executionCreateTime(long executionId) throws SQLException;

        /** 订单超时时间（oms_order_setting.normal_order_overtime，单位分钟）；读不到则无法确认。 */
        Integer normalOrderOvertime() throws SQLException;

        /** 以 {@code boundary} 为界统计“已超时但仍未关闭”的订单数，0 表示该时间窗内已处理干净。 */
        long overdueUnclosedOrderCount(Timestamp boundary) throws SQLException;

        /**
         * 该 SKU 当前的 lock_stock。行不存在返回 {@code null}，表示无法确认，不能理解为账面正常。
         */
        Integer stockLockStock(long skuId) throws SQLException;

        /**
         * 该 SKU 的在途量：未支付且未删除的订单行数量之和。
         *
         * <p>由本类独立重算（原生 JDBC），不复用 portal 的 DAO：共用一份 SQL 等于让被测实现自证，
         * 写入口的条件写错时这里会跟着错。条件与后台只读对账接口一致：
         * {@code status=0 AND IFNULL(delete_status,0)=0}；秒杀订单同样写入 oms_order / oms_order_item。
         */
        long stockInflight(long skuId) throws SQLException;

        /**
         * 订单的 status、confirm_status、receive_time，行不存在返回 {@code null}。
         * 由本类独立重算，不复用 portal 的 DAO。
         */
        java.util.Map<String, Object> orderReceiveState(long orderId) throws SQLException;

        /**
         * 该订单包含的 SKU 清单（去重、升序；没有商品行则为空）。
         * 以 {@code oms_order_item} 为驱动表，与只读复算侧取同一批行；不复用 portal 的 DAO，由本类独立重算。
         */
        java.util.List<Long> orderItemSkus(long orderId) throws SQLException;

        /**
         * 证据行（sku 98 / 102）的 {@code lock_stock} 当前值。行不存在返回 {@code null}，表示无法确认。
         *
         * <p>核对的是绝对值 -24 与 -8，而不是“仍然是负数”：换成另一个负值同样会毁掉证据，
         * 因此一旦不等于原值就判 FAILED，交人工查看。
         */
        Integer protectedEvidenceLockStock(long skuId) throws SQLException;
    }

    private final Readings readings;

    /** 单动作验证器：统一 {@code (targetId, executionId, idempotencyKey)} 形状，参数按动作语义取用（可忽略）。 */
    @FunctionalInterface
    interface ActionVerifier {
        Result verify(long targetId, long executionId, String idempotencyKey);
    }

    private final Map<String, ActionVerifier> verifiers;

    @Autowired
    public OpsRepairVerifier(DataSource dataSource, StringRedisTemplate redisTemplate,
                             @Value("${redis.database}") String namespace, SearchIndexClient searchIndexClient) {
        this(new JdbcReadings(dataSource, redisTemplate, namespace, searchIndexClient));
    }

    /** 供测试注入读数来源：只替换数据来源，不改变判定逻辑。 */
    public OpsRepairVerifier(Readings readings) {
        this.readings = readings;
        this.verifiers = buildVerifiers();
    }

    /**
     * 建「动作 → 验证器」分派表；这里是唯一登记处，不要在 {@code verifyForAction} 里再写分支。
     * 网关启动时经 {@link #verifiableActions()} 与动作注册表做一致性断言
     * （enabled 且非 readonly 的动作缺验证器 ⇒ 拒绝启动，见 {@code OpsActionConsistency}）。
     */
    private Map<String, ActionVerifier> buildVerifiers() {
        Map<String, ActionVerifier> map = new LinkedHashMap<>();
        map.put(ACTION_RECONCILE_ORDER_PAYMENT, (targetId, executionId, idempotencyKey) ->
                verifyOrderPayment(targetId, executionId, idempotencyKey));
        map.put(ACTION_RETURN_COUPON_BY_ORDER, (targetId, executionId, key) ->
                verifyReturnCoupon(targetId, executionId));
        map.put(ACTION_RECONCILE_SECKILL_STOCK, (targetId, executionId, key) ->
                verifySeckillStock(targetId, executionId));
        map.put(ACTION_REPLAY_ES_SYNC_FAILURE, (targetId, executionId, key) ->
                verifyEsSyncReplay(executionId));
        map.put(ACTION_RUN_TIMEOUT_CANCEL_SWEEP, (targetId, executionId, key) ->
                verifyTimeoutCancelSweep(executionId));
        map.put(ACTION_RECONCILE_STOCK_LOCK_LEDGER, (targetId, executionId, key) ->
                verifyStockLockLedger(targetId));
        map.put(ACTION_RECONCILE_ORDER_STOCK_DELTA, (targetId, executionId, key) ->
                verifyOrderStockDelta(targetId));
        map.put(ACTION_RECEIVE_STATUS, (targetId, executionId, key) ->
                verifyReceiveStatus(targetId));
        map.put(ACTION_CLOSE_PAID_ORDER, (targetId, executionId, key) ->
                verifyPaidOrderClosed(targetId));
        map.put(ACTION_RECONCILE_COUPON_QUOTA, (targetId, executionId, key) ->
                verifyCouponQuota(targetId));
        map.put(ACTION_RESTORE_ORDER_VISIBILITY, (targetId, executionId, key) ->
                verifyRestoreVisibility(targetId));
        map.put(ACTION_HANDLE_RETURN_APPLY, (targetId, executionId, key) ->
                verifyHandleReturnApply(targetId, executionId));
        map.put(ACTION_RECONCILE_REFUND_STATUS, (targetId, executionId, key) ->
                verifyRefundStatus(targetId));
        map.put(ACTION_EXECUTE_APPROVED_REFUND, (targetId, executionId, key) ->
                verifyExecuteApprovedRefund(targetId));
        return map;
    }

    /** 有独立验证实现的动作键集（只读视图）；一致性断言与运维自检读它。 */
    public Set<String> verifiableActions() {
        return Set.copyOf(verifiers.keySet());
    }

    /** 该动作是否有独立验证器；没有则 {@code verifyForAction} 只能给 INCONCLUSIVE。 */
    public boolean hasVerifier(String action) {
        return verifiers.containsKey(action);
    }

    /**
     * 按动作名验证一次执行是否真的恢复了业务状态；未登记的动作返回 INCONCLUSIVE，不当作通过。
     *
     * @param action         动作名，取自计划或执行记录中冻结的值
     * @param targetId       目标对象主键（订单类动作是 oms_order.id；券类动作是该订单 id）
     * @param executionId    执行记录主键，用于核对审计行
     * @param idempotencyKey 幂等键 {@code {plan_id}:{action}:{attempt}}，用于核对回执条数
     */
    public Result verifyForAction(String action, long targetId, long executionId, String idempotencyKey) {
        return verifyForAction(action, targetId, executionId, idempotencyKey, false);
    }

    /**
     * 带 NOOP 标志的验证入口：NOOP 时只验目标态不变量，⛔ 不要求本次执行专属证据
     * （回执条数、{@code handle_man=ops:<executionId>}）。
     *
     * <p>为什么需要：网关在 NOOP 时跳过执行器派发，但仍会调验证器收口；若沿用执行口径，
     * 目标态已一致的订单会被判 FAILED（R1 现证）。
     */
    public Result verifyForAction(String action, long targetId, long executionId, String idempotencyKey,
                                  boolean noop) {
        if (noop) {
            if (ACTION_RECONCILE_ORDER_PAYMENT.equals(action)) {
                return verifyOrderPayment(targetId, executionId, idempotencyKey, false);
            }
            if (ACTION_HANDLE_RETURN_APPLY.equals(action)) {
                return verifyHandleReturnApply(targetId, executionId, false);
            }
        }
        ActionVerifier verifier = verifiers.get(action);
        return verifier != null
                ? verifier.verify(targetId, executionId, idempotencyKey)
                : new Result(INCONCLUSIVE, List.of());
    }

    /**
     * 验证订单支付修复，等同 {@link #verifyOrderPayment}；保留原签名供既有调用方使用。
     *
     * @param orderId        目标订单主键，取自执行记录中冻结的值
     * @param executionId    执行记录主键，用于核对审计行
     * @param idempotencyKey 幂等键 {@code {plan_id}:{action}:{attempt}}，用于核对回执条数
     */
    public Result verify(long orderId, long executionId, String idempotencyKey) {
        return verifyOrderPayment(orderId, executionId, idempotencyKey);
    }

    /** 订单支付修复的校验：V1 订单已支付、V2 支付方式合法、V4 无进行中的退款、V5 本次执行恰有一条回执。 */
    private Result verifyOrderPayment(long orderId, long executionId, String idempotencyKey) {
        return verifyOrderPayment(orderId, executionId, idempotencyKey, true);
    }

    /**
     * 订单支付修复的校验实现；{@code requireExecutionReceipt=false} 用于 NOOP：
     * V5（本次回执）只在真执行时要求，NOOP 以 V1/V2/V4 的目标态不变量收口。
     */
    private Result verifyOrderPayment(long orderId, long executionId, String idempotencyKey,
                                      boolean requireExecutionReceipt) {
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

            // V2：只校验支付方式字段非空且为已知方式（1 或 2），不查询支付通道的实际结果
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
            // NOOP 时没有本次执行，不要求回执（只验目标态不变量）。
            boolean v5 = true;
            if (requireExecutionReceipt) {
                long receipts = readings.receiptCount(idempotencyKey);
                v5 = receipts == 1L;
                Map<String, Object> v5a = new LinkedHashMap<>();
                v5a.put("receipts", receipts);
                rs.add(new InvariantReading("V5", v5, v5a));
            }

            // V6：本次执行的审计行，只记录，不参与判定
            long audits = readings.auditCount(executionId);
            Map<String, Object> v6a = new LinkedHashMap<>();
            v6a.put("audits", audits);
            v6a.put(V6_NOTE_KEY, V6_NOTE_TEXT);
            // 审计行由执行入口在受理时写入、验证必在其后，读数恒为真，因此不计入判定；
            // 本次执行与结果的对应关系靠 V1/V2/V4/V5 确认。
            rs.add(new InvariantReading("V6", audits >= 1L, v6a));

            boolean all = v1 && v2 && v4 && v5;
            return new Result(all ? VERIFIED : FAILED, rs);
        } catch (SQLException e) {
            // 读不到权威数据：记为无法确认，由上层转 ESCALATED，不自动重试，既不算失败也不算通过
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 按订单归还优惠券（return_coupon_by_order）的校验：D1 = 该订单名下不再有 use_status=1 的券，
     * 即已核销的券回到未使用状态，且 order_id / order_sn 已清空。
     *
     * <p>本动作不写 ops_reconcile_receipt（该表的 order_status_after 描述订单状态，不为券动作编造值），
     * 因此没有“本次副作用恰好一次”的回执读数。幂等由按 use_status 的条件更新与
     * ops_repair_execution 的 UNIQUE(plan_id) 约束保证。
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
            Map<String, Object> v6a = new LinkedHashMap<>();
            v6a.put("audits", audits);
            v6a.put(V6_NOTE_KEY, V6_NOTE_TEXT);
            // V6 不参与判定（理由同 verifyOrderPayment）。
            rs.add(new InvariantReading("V6", audits >= 1L, v6a));

            return new Result(d1 ? VERIFIED : FAILED, rs);
        } catch (SQLException e) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 秒杀余量重推（reconcile_seckill_stock）的校验：S1 = Redis 余量与数据库应然余量相等；
     * V6 = 本次动作写下的 oms_seckill_stock_audit(mode=RECONCILE) 行存在。
     *
     * <p>注意：后台的 {@code SeckillStockAdminServiceImpl#reconcile} 在 Redis 已等于目标值时会提前返回、
     * 不写审计行，此时 V6 判为失败——本校验只认可实际执行过的重推，不把“本来就没动”算作修复成功。
     * Redis 或 SQL 读取失败时结论为无法确认。
     */
    private Result verifySeckillStock(long seckillGoodsId, long executionId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            Integer redis = readings.seckillRedisRemaining(seckillGoodsId);
            Integer db = readings.seckillDbRemaining(seckillGoodsId);
            boolean s1 = redis != null && db != null && redis.equals(db);
            Map<String, Object> s1a = new LinkedHashMap<>();
            s1a.put("seckill_goods_id", seckillGoodsId);
            s1a.put("redis_remaining", redis);
            s1a.put("db_remaining", db);
            rs.add(new InvariantReading("S1", s1, s1a));

            long audits = readings.seckillReconcileAuditCount(seckillGoodsId);
            boolean v6 = audits >= 1L;
            Map<String, Object> v6a = new LinkedHashMap<>();
            v6a.put("reconcile_audits", audits);
            rs.add(new InvariantReading("V6", v6, v6a));

            return new Result(s1 && v6 ? VERIFIED : FAILED, rs);
        } catch (Exception e) {
            // Redis 连接失败与 SQL 异常同等处理：无法确认，不算通过也不算失败
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * ES 同步失败重放（replay_es_sync_failure）的校验：E1 = 失败记录中的 PENDING 清零；
     * E2 = 本次窗口内被标记解决的商品的 ES 文档都存在；V6 = 本次执行的审计行存在。
     *
     * <p>该动作是异步的：执行入口只把 PENDING 商品入队就返回，真正把记录标为已解决发生在
     * es-index-sync 线程的 syncOne 中（成功才标 RESOLVED），因此执行刚结束时通常仍读到 PENDING 大于 0，
     * 这时结论为 INCONCLUSIVE（既可能还在跑、也可能永久失败，此刻无法区分），由上层继续轮询。
     *
     * <p>E1 未通过记 INCONCLUSIVE；E2 未通过（记录已清零却查不到 ES 文档）记 FAILED，
     * 那正是“销了账但索引没落地”的缺陷，不能降级为无法确认。
     */
    private Result verifyEsSyncReplay(long executionId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            long pending = readings.esSyncPendingCount(executionId);
            boolean e1 = pending == 0L;
            Map<String, Object> e1a = new LinkedHashMap<>();
            e1a.put("pending_fail_log", pending);
            rs.add(new InvariantReading("E1", e1, e1a));

            long audits = readings.auditCount(executionId);
            Map<String, Object> v6a = new LinkedHashMap<>();
            v6a.put("audits", audits);
            v6a.put(V6_NOTE_KEY, V6_NOTE_TEXT);
            // V6 不参与判定（见 V6_NOTE_TEXT）。
            rs.add(new InvariantReading("V6", audits >= 1L, v6a));

            // E2 只在失败记录清零后才有意义，否则“该查哪些商品”本身还不成立
            boolean e2 = e1;
            Map<String, Object> e2a = new LinkedHashMap<>();
            if (e1) {
                List<Long> resolved = readings.esSyncResolvedProductIds(executionId);
                Set<Long> expected = new HashSet<>(resolved);
                Set<Long> existing = readings.esExistingDocIds(resolved);
                e2 = expected.equals(existing);
                e2a.put("resolved_products", expected.size());
                e2a.put("es_docs_found", existing.size());
            } else {
                e2a.put("skipped", "失败账未清零 ⇒ 本条不评");
            }
            rs.add(new InvariantReading("E2", e2, e2a));

            if (e1 && e2) {
                return new Result(VERIFIED, rs);
            }
            if (!e1) {
                return new Result(INCONCLUSIVE, rs);
            }
            return new Result(FAILED, rs);
        } catch (Exception e) {
            // 读不到权威数据（数据库或 ES 对账接口）：无法确认；异步动作下由上层继续轮询
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 超时未关订单扫描（run_timeout_cancel_sweep）的校验：W1 = 以本次执行时刻为界，
     * “已超时但仍未关闭”的订单清零；V6 = 本次执行审计行存在。
     *
     * <p>该动作是批量任务，没有单一订单目标，因此不使用 targetId。
     *
     * <p>W1 的时间界 = 执行行 create_time 减去 oms_order_setting.normal_order_overtime 分钟。
     * 执行行在扫描之前写入，按此界取到的集合是实际扫描集合的子集：扫描成功则残余必为 0；
     * 扫描之后才到期的订单不在集合内，不会被误判成“没扫干净”。残余大于 0 说明确实有订单没关掉
     * （例如因账实不符被事务回滚），判 FAILED。缺少设置行或执行行时结论为无法确认。
     */
    private Result verifyTimeoutCancelSweep(long executionId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            Timestamp executedAt = readings.executionCreateTime(executionId);
            Integer overtime = readings.normalOrderOvertime();
            if (executedAt == null || overtime == null || overtime <= 0) {
                // 缺少时间界或超时配置：无法确认，不能当作已经扫干净
                return new Result(INCONCLUSIVE, rs);
            }
            Timestamp boundary = new Timestamp(executedAt.getTime() - overtime * 60_000L);
            long residual = readings.overdueUnclosedOrderCount(boundary);
            boolean w1 = residual == 0L;
            Map<String, Object> w1a = new LinkedHashMap<>();
            w1a.put("execution_create_time", executedAt.toString());
            w1a.put("timeout_minutes", overtime);
            w1a.put("boundary_exclusive", boundary.toString());
            w1a.put("overdue_unclosed_remaining", residual);
            rs.add(new InvariantReading("W1", w1, w1a));

            long audits = readings.auditCount(executionId);
            Map<String, Object> v6a = new LinkedHashMap<>();
            v6a.put("audits", audits);
            v6a.put(V6_NOTE_KEY, V6_NOTE_TEXT);
            // V6 不参与判定（见 V6_NOTE_TEXT）。
            rs.add(new InvariantReading("V6", audits >= 1L, v6a));

            return new Result(w1 ? VERIFIED : FAILED, rs);
        } catch (SQLException e) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 关闭已支付订单（close_paid_order）的校验：C1 = 订单 status=4（已关闭）。
     *
     * <p>只看数据库读数，不参考 portal 的 HTTP 响应；读不到数据即无法确认，不当作通过。
     */
    private Result verifyPaidOrderClosed(long orderId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            Long status = readings.orderStatus(orderId);
            if (status == null) {
                return new Result(INCONCLUSIVE, rs);
            }
            boolean c1 = status == 4L;
            Map<String, Object> actual = new LinkedHashMap<>();
            actual.put("order_id", orderId);
            actual.put("status", status);
            actual.put("expect", 4);
            rs.add(new InvariantReading("C1", c1, actual));
            return new Result(c1 ? VERIFIED : FAILED, rs);
        } catch (SQLException ex) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 恢复订单可见性（restore_order_visibility）的校验：
     * V1 = delete_status 归 0（订单重新可见）；
     * V2 = status 仍为 1 或 2，没有被顺带改动。
     *
     * <p>V2 是本动作的核心约束：“只回滚可见性”意味着订单状态位不允许改动。
     */
    private Result verifyRestoreVisibility(long orderId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            Map<String, Object> st = readings.orderVisibilityState(orderId);
            if (st == null) {
                return new Result(INCONCLUSIVE, rs);
            }
            long del = ((Number) st.get("delete_status")).longValue();
            long status = ((Number) st.get("status")).longValue();
            Map<String, Object> v1a = new LinkedHashMap<>();
            v1a.put("order_id", orderId);
            v1a.put("delete_status", del);
            v1a.put("expect", 0);
            rs.add(new InvariantReading("V1", del == 0L, v1a));
            Map<String, Object> v2a = new LinkedHashMap<>();
            v2a.put("status", status);
            v2a.put("expect", "1|2（⛔ 未被顺手动）");
            rs.add(new InvariantReading("V2", status == 1L || status == 2L, v2a));
            return new Result(del == 0L && (status == 1L || status == 2L) ? VERIFIED : FAILED, rs);
        } catch (SQLException ex) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 处理退货申请（handle_return_apply）的校验：
     * V1 = 申请单 status 变为 1（确认退货）；
     * V2 = handle_man 等于 {@code ops:<executionId>}，即由本次受控执行写入；后台人工操作写入的是操作人名，
     *      不应被认作本动作的产物；
     * V3 = return_amount 大于 0 且不超过订单 pay_amount——执行器已有一道金额校验，这里是独立复核。
     *
     * <p>{@code requireExecution=false} 用于 NOOP：只验 V1（status=1），不要求本次执行专属的
     * handle_man / 金额证据（目标态可能由他方达成）。
     */
    private Result verifyHandleReturnApply(long applyId, long executionId) {
        return verifyHandleReturnApply(applyId, executionId, true);
    }

    private Result verifyHandleReturnApply(long applyId, long executionId, boolean requireExecution) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            Map<String, Object> st = readings.returnApplyState(applyId);
            if (st == null) {
                return new Result(INCONCLUSIVE, rs);
            }
            long status = ((Number) st.get("status")).longValue();
            Map<String, Object> v1a = new LinkedHashMap<>();
            v1a.put("apply_id", applyId);
            v1a.put("status", status);
            v1a.put("expect", 1);
            rs.add(new InvariantReading("V1", status == 1L, v1a));
            boolean v2 = true;
            boolean v3 = true;
            if (requireExecution) {
                String handleMan = (String) st.get("handle_man");
                java.math.BigDecimal amount = (java.math.BigDecimal) st.get("return_amount");
                java.math.BigDecimal payAmount = (java.math.BigDecimal) st.get("pay_amount");
                String expectMan = "ops:" + executionId;
                Map<String, Object> v2a = new LinkedHashMap<>();
                v2a.put("handle_man", handleMan);
                v2a.put("expect", expectMan);
                v2 = expectMan.equals(handleMan);
                rs.add(new InvariantReading("V2", v2, v2a));
                v3 = amount != null && amount.signum() > 0
                        && payAmount != null && amount.compareTo(payAmount) <= 0;
                Map<String, Object> v3a = new LinkedHashMap<>();
                v3a.put("return_amount", amount);
                v3a.put("pay_amount", payAmount);
                v3a.put("expect", ">0 且 ≤ pay_amount");
                rs.add(new InvariantReading("V3", v3, v3a));
            }
            return new Result(status == 1L && v2 && v3 ? VERIFIED : FAILED, rs);
        } catch (SQLException ex) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 退款结果对账（reconcile_refund_status）的校验：
     * V1 = refund_status 已收敛到终态（1 成功 / 2 支付通道明确失败），不再是 0（已发起、结果未知）；
     * V2 = refund_trade_no 非空（没有退款单号说明从未向通道查询过）。
     *
     * <p>refund_status 仍为 0 时结论是 INCONCLUSIVE：通道查不到结果时保持未知是允许的终态，
     * 既不判成功也不判失败。
     */
    private Result verifyRefundStatus(long applyId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            Map<String, Object> st = readings.refundStatusState(applyId);
            if (st == null) {
                return new Result(INCONCLUSIVE, rs);
            }
            long refundStatus = ((Number) st.get("refund_status")).longValue();
            String tradeNo = (String) st.get("refund_trade_no");
            Map<String, Object> v1a = new LinkedHashMap<>();
            v1a.put("apply_id", applyId);
            v1a.put("refund_status", refundStatus);
            v1a.put("expect", "1|2（不再是 unknown(0)）");
            rs.add(new InvariantReading("V1", refundStatus == 1L || refundStatus == 2L, v1a));
            Map<String, Object> v2a = new LinkedHashMap<>();
            v2a.put("refund_trade_no_present", tradeNo != null && !tradeNo.isBlank());
            v2a.put("expect", true);
            rs.add(new InvariantReading("V2", tradeNo != null && !tradeNo.isBlank(), v2a));
            if (refundStatus == 0L) {
                return new Result(INCONCLUSIVE, rs);
            }
            return new Result(refundStatus == 1L || refundStatus == 2L ? VERIFIED : FAILED, rs);
        } catch (SQLException ex) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 执行已批准退款（execute_approved_refund，本地模拟实现）的校验：
     * V1 = refund_status 为 1（退款成功状态通过带条件的更新写入，只允许成功一次）；
     * V2 = 该订单名下已无未归还的已核销券（退款成功收尾时一并回退券；无券的订单天然为 0）。
     *
     * <p>积分冲销没有对应的 V3：冲销直接增减 ums_member 的 integration / growth，没有明细记录，
     * 无法独立核对；硬加一条只能复述写入动作，起不到验证作用，因此不设。
     */
    private Result verifyExecuteApprovedRefund(long applyId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            Map<String, Object> st = readings.refundExecutionState(applyId);
            if (st == null) {
                return new Result(INCONCLUSIVE, rs);
            }
            long refundStatus = ((Number) st.get("refund_status")).longValue();
            Long orderId = st.get("order_id") == null ? null : ((Number) st.get("order_id")).longValue();
            Map<String, Object> v1a = new LinkedHashMap<>();
            v1a.put("apply_id", applyId);
            v1a.put("refund_status", refundStatus);
            v1a.put("expect", 1);
            rs.add(new InvariantReading("V1", refundStatus == 1L, v1a));
            boolean couponOk;
            Map<String, Object> v2a = new LinkedHashMap<>();
            if (orderId == null) {
                couponOk = false;
                v2a.put("order_id", null);
                v2a.put("expect", "订单可读（券回退以订单为界）");
            } else {
                long unreturned = readings.unreturnedCouponCount(orderId);
                couponOk = unreturned == 0L;
                v2a.put("order_id", orderId);
                v2a.put("unreturned_coupons", unreturned);
                v2a.put("expect", 0);
            }
            rs.add(new InvariantReading("V2", couponOk, v2a));
            // refund_status 为 0（结果未知）说明可能已经提交但响应丢失，判为无法确认。
            // 若判 FAILED，会把“钱可能已退”说成“未生效”；与 verifyRefundStatus 的处理一致。
            if (refundStatus == 0L) {
                return new Result(INCONCLUSIVE, rs);
            }
            return new Result(refundStatus == 1L && couponOk ? VERIFIED : FAILED, rs);
        } catch (Exception ex) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 券配额对账（reconcile_coupon_quota）的校验：
     * Q1 = receive_count 与 sms_coupon_history 行数之差为 0（账实相符）；Q2 = 剩余量 count >= 0。
     *
     * <p>刻意不校验“总量守恒”：count + receive 不变是 portal 写入时的约定，验证侧只关心结果是否可信。
     * 把写入实现细节抄进验证器，会让两边一起出错时互相背书。
     */
    private Result verifyCouponQuota(long couponId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            Map<String, Object> st = readings.couponQuotaState(couponId);
            if (st == null) {
                return new Result(INCONCLUSIVE, rs);
            }
            long count = ((Number) st.get("count")).longValue();
            long receive = ((Number) st.get("receive_count")).longValue();
            long hist = ((Number) st.get("history_rows")).longValue();
            long drift = receive - hist;
            Map<String, Object> q1a = new LinkedHashMap<>();
            q1a.put("coupon_id", couponId);
            q1a.put("receive_count", receive);
            q1a.put("history_rows", hist);
            q1a.put("drift", drift);
            rs.add(new InvariantReading("Q1", drift == 0L, q1a));
            Map<String, Object> q2a = new LinkedHashMap<>();
            q2a.put("count", count);
            q2a.put("expect", ">= 0");
            rs.add(new InvariantReading("Q2", count >= 0L, q2a));
            return new Result(drift == 0L && count >= 0L ? VERIFIED : FAILED, rs);
        } catch (SQLException ex) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 收货状态修复（reconcile_receive_status）的校验：
     * R1 = 订单 status=3（已收货）；R2 = confirm_status=1 且 receive_time 非空。
     */
    private Result verifyReceiveStatus(long orderId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            java.util.Map<String, Object> st = readings.orderReceiveState(orderId);
            if (st == null) {
                return new Result(INCONCLUSIVE, rs);
            }
            long status = ((Number) st.get("status")).longValue();
            long confirm = ((Number) st.get("confirm_status")).longValue();
            Object receiveTime = st.get("receive_time");
            // R1：订单已到“已收货”状态（status=3）
            boolean r1 = status == 3L;
            Map<String, Object> r1a = new LinkedHashMap<>();
            r1a.put("order_id", orderId);
            r1a.put("status", status);
            r1a.put("expect", 3);
            rs.add(new InvariantReading("R1", r1, r1a));
            // R2：收货完成标记齐全（confirm_status=1 且 receive_time 非空）
            boolean r2 = confirm == 1L && receiveTime != null;
            Map<String, Object> r2a = new LinkedHashMap<>();
            r2a.put("confirm_status", confirm);
            r2a.put("receive_time", String.valueOf(receiveTime));
            rs.add(new InvariantReading("R2", r2, r2a));
            return new Result(r1 && r2 ? VERIFIED : FAILED, rs);
        } catch (SQLException ex) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 库存锁定账修复（reconcile_stock_lock_ledger）的校验：
     * L1 = 该 SKU 的 lock_stock 等于其所有在途订单量之和（由本类独立重算）；
     * E = 证据行 sku 98 / 102 的 lock_stock 仍为 -24 / -8。
     *
     * <p>修复成功之后若又有并发下单，L1 会一度失败。这个方向是保守的：只有真有偏差才失败，
     * 宁可误报交人工或下一轮处理，也不会把有问题的账判成通过。
     *
     * <p>E 必须放进校验，因为执行侧按规定必须拒绝修改这两行；若只靠 L1，被修 SKU 之外的证据行
     * 被误改时根本发现不了。
     *
     * <p>目标主键 targetId 就是 pms_sku_stock.id；网关把参数 sku_id 冻结在执行记录的 order_id 列。
     * SKU 不存在、证据行缺失或 SQL 异常时结论为无法确认。
     */
    private Result verifyStockLockLedger(long skuId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            Integer lock = readings.stockLockStock(skuId);
            if (lock == null) {
                return new Result(INCONCLUSIVE, rs);
            }
            long inflight = readings.stockInflight(skuId);
            boolean l1 = lock.longValue() == inflight;
            Map<String, Object> l1a = new LinkedHashMap<>();
            l1a.put("sku_id", skuId);
            l1a.put("lock_stock", lock);
            l1a.put("inflight", inflight);
            rs.add(new InvariantReading("L1", l1, l1a));

            Integer a = readings.protectedEvidenceLockStock(EVIDENCE_SKU_A);
            Integer b = readings.protectedEvidenceLockStock(EVIDENCE_SKU_B);
            if (a == null || b == null) {
                // 证据行不存在时无法判断它是否被改动，结论记为无法确认
                return new Result(INCONCLUSIVE, rs);
            }
            boolean e = a == EVIDENCE_LOCK_A && b == EVIDENCE_LOCK_B;
            Map<String, Object> ea = new LinkedHashMap<>();
            ea.put("sku_98_lock_stock", a);
            ea.put("sku_102_lock_stock", b);
            ea.put("expected", EVIDENCE_LOCK_A + " / " + EVIDENCE_LOCK_B);
            rs.add(new InvariantReading("E", e, ea));

            return new Result(l1 && e ? VERIFIED : FAILED, rs);
        } catch (SQLException ex) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 逐单库存偏差修复（reconcile_order_stock_delta）的校验：
     * L1 = 该订单每个 SKU 的 lock_stock 等于该 SKU 的在途量（独立重算，条件与只读对账接口一致）；
     * E = 证据行 98 / 102 的值未被改动。
     *
     * <p>订单没有商品行，或商品全是证据行时没有可比对象，结论为无法确认：
     * “没有反例”不等于账实相符。
     */
    private Result verifyOrderStockDelta(long orderId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            java.util.List<Long> skus = readings.orderItemSkus(orderId);
            if (skus == null || skus.isEmpty()) {
                return new Result(INCONCLUSIVE, rs);
            }
            boolean l1 = true;
            int compared = 0;
            Map<String, Object> l1a = new LinkedHashMap<>();
            l1a.put("order_id", orderId);
            for (long skuId : skus) {
                if (skuId == EVIDENCE_SKU_A || skuId == EVIDENCE_SKU_B) {
                    continue;   // 证据行不参与 L1，由 E 单独核对绝对值
                }
                Integer lock = readings.stockLockStock(skuId);
                if (lock == null) {
                    return new Result(INCONCLUSIVE, rs);
                }
                long inflight = readings.stockInflight(skuId);
                l1 &= lock.longValue() == inflight;
                compared++;
                l1a.put("sku_" + skuId, lock + " vs Σ在途 " + inflight);
            }
            // 若订单的商品全是证据行，循环一次也没比较：空集合不代表账实相符，
            // 而是“没有可判对象”，应记无法确认，不计入成功。
            if (compared == 0) {
                l1a.put("compared", 0);
                l1a.put("reason", "该单的商品只有证据行（sku 98/102）⇒ L1 没有可判对象");
                rs.add(new InvariantReading("L1", false, l1a));
                return new Result(INCONCLUSIVE, rs);
            }
            l1a.put("compared", compared);
            rs.add(new InvariantReading("L1", l1, l1a));

            Integer a = readings.protectedEvidenceLockStock(EVIDENCE_SKU_A);
            Integer b = readings.protectedEvidenceLockStock(EVIDENCE_SKU_B);
            if (a == null || b == null) {
                return new Result(INCONCLUSIVE, rs);
            }
            boolean e = a == EVIDENCE_LOCK_A && b == EVIDENCE_LOCK_B;
            Map<String, Object> ea = new LinkedHashMap<>();
            ea.put("sku_98_lock_stock", a);
            ea.put("sku_102_lock_stock", b);
            ea.put("expected", EVIDENCE_LOCK_A + " / " + EVIDENCE_LOCK_B);
            rs.add(new InvariantReading("E", e, ea));

            return new Result(l1 && e ? VERIFIED : FAILED, rs);
        } catch (SQLException ex) {
            return new Result(INCONCLUSIVE, rs);
        }
    }
    /** 默认读数实现：对 ops_ 与 oms_ 相关表执行只读 JDBC 查询，所有参数都走占位符。 */
    static final class JdbcReadings implements Readings {
        private final DataSource dataSource;
        private final StringRedisTemplate redisTemplate;
        private final String namespace;
        private final SearchIndexClient searchIndexClient;

        JdbcReadings(DataSource dataSource, StringRedisTemplate redisTemplate, String namespace,
                     SearchIndexClient searchIndexClient) {
            this.dataSource = dataSource;
            this.redisTemplate = redisTemplate;
            this.namespace = namespace;
            this.searchIndexClient = searchIndexClient;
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
            // Connector/J 8 起 getObject() 对 DATETIME 返回 java.time.LocalDateTime 而不是 Timestamp；
            // 只认 Timestamp 会把已支付订单读成 payment_time=null，导致 V1 永远失败。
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
            // refund_status 由 upgrade-payment.sql 新增，MyBatis 生成的模型里没有，因此用原生 JDBC 读取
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
            // 审计键格式为 exec:{execution_id}:{phase}:{fence}，按前缀统计本次执行的审计行
            Object v = scalar("SELECT COUNT(*) FROM ops_audit_event WHERE event_key LIKE ?",
                    "exec:" + executionId + ":%");
            return v == null ? 0L : ((Number) v).longValue();
        }

        @Override
        public long unreturnedCouponCount(long orderId) throws SQLException {
            // sms_coupon_history.order_id 是 bigint，可直接用订单主键等值比较
            Object v = scalar("SELECT COUNT(*) FROM sms_coupon_history WHERE order_id = ? AND use_status = 1", orderId);
            return v == null ? 0L : ((Number) v).longValue();
        }

        @Override
        public Integer seckillRedisRemaining(long seckillGoodsId) throws SQLException {
            // 键名需要场次与商品两个坐标，先查关联行；行不存在就没有键可用
            long sessionId;
            long productId;
            try (Connection c = dataSource.getConnection();
                 PreparedStatement ps = c.prepareStatement("SELECT flash_promotion_session_id, product_id"
                         + " FROM sms_flash_promotion_product_relation WHERE id = ?")) {
                ps.setLong(1, seckillGoodsId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    sessionId = rs.getLong(1);
                    productId = rs.getLong(2);
                }
            }
            String value = redisTemplate.opsForValue().get(SeckillKeyUtil.stock(namespace, sessionId, productId));
            if (value == null) {
                return null;
            }
            try {
                return Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                // 与后台 readRemaining 一致：值不是数字按读不出处理（键存在但值损坏，两侧必然不等）
                return null;
            }
        }

        @Override
        public Integer seckillDbRemaining(long seckillGoodsId) throws SQLException {
            // 独立重算，不复用后台 DAO：可售量减去未取消的已购量
            Object v = scalar("SELECT r.flash_promotion_count - IFNULL((SELECT SUM(p.quantity)"
                    + " FROM oms_seckill_purchase p WHERE p.session_id = r.flash_promotion_session_id"
                    + " AND p.product_id = r.product_id AND p.cancelled = 0), 0)"
                    + " FROM sms_flash_promotion_product_relation r WHERE r.id = ?", seckillGoodsId);
            return v == null ? null : ((Number) v).intValue();
        }

        @Override
        public long seckillReconcileAuditCount(long seckillGoodsId) throws SQLException {
            Object v = scalar("SELECT COUNT(*) FROM oms_seckill_stock_audit"
                    + " WHERE seckill_goods_id = ? AND mode = 'RECONCILE'", seckillGoodsId);
            return v == null ? 0L : ((Number) v).longValue();
        }

        @Override
        public long esSyncPendingCount(long executionId) throws SQLException {
            // 只统计本次执行开始之前就存在的待处理记录（create_time ≤ 执行行 create_time）。
            // 若统计全表，执行之后新增的失败记录会把 E1 永久压成未清零，而那与本次动作无关。
            Object v = scalar("SELECT COUNT(*) FROM pms_es_sync_fail_log f"
                    + " WHERE f.status = 'PENDING' AND f.create_time <= (SELECT e.create_time"
                    + " FROM ops_repair_execution e WHERE e.id = ?)", executionId);
            return v == null ? 0L : ((Number) v).longValue();
        }

        @Override
        public List<Long> esSyncResolvedProductIds(long executionId) throws SQLException {
            // 本次执行窗口内被标记解决的商品；replay_time 从执行行 create_time 起算并放宽 5 秒，
            // 避免 DATETIME(0) 秒截断
            return scalars("SELECT DISTINCT f.product_id FROM pms_es_sync_fail_log f"
                    + " WHERE f.status = 'RESOLVED' AND f.replay_time IS NOT NULL"
                    + " AND f.replay_time >= (SELECT DATE_SUB(e.create_time, INTERVAL 5 SECOND)"
                    + " FROM ops_repair_execution e WHERE e.id = ?) ORDER BY f.product_id", executionId);
        }

        @Override
        public Set<Long> esExistingDocIds(List<Long> ids) throws SQLException {
            if (ids == null || ids.isEmpty()) {
                return Set.of();
            }
            CommonResult<List<Long>> r = searchIndexClient.existingDocIds(ids);
            if (r == null || r.getCode() != ResultCode.SUCCESS.getCode() || r.getData() == null) {
                // 对账接口没有返回成功结果：抛异常交上层记无法确认，不能理解为 ES 里没有这些文档
                throw new SQLException("ES 对账口未回成功信封：code=" + (r == null ? "null" : r.getCode()));
            }
            return new HashSet<>(r.getData());
        }

        @Override
        public Timestamp executionCreateTime(long executionId) throws SQLException {
            Object v = scalar("SELECT create_time FROM ops_repair_execution WHERE id = ?", executionId);
            if (v instanceof Timestamp) {
                return (Timestamp) v;
            }
            // 同 paymentTime：Connector/J 8 对 DATETIME 返回 LocalDateTime
            if (v instanceof java.time.LocalDateTime) {
                return Timestamp.valueOf((java.time.LocalDateTime) v);
            }
            return null;
        }

        @Override
        public Integer normalOrderOvertime() throws SQLException {
            Object v = scalar("SELECT normal_order_overtime FROM oms_order_setting WHERE id = 1");
            return v == null ? null : ((Number) v).intValue();
        }

        @Override
        public long overdueUnclosedOrderCount(Timestamp boundary) throws SQLException {
            // 条件与 PortalOrderDao.xml 的 getTimeOutOrders 一致，但由本类独立重算，不复用 portal 的 DAO；
            // 时间界由调用方算好传入，SQL 里不用 NOW()，否则这条校验就不再以执行时刻为界
            Object v = scalar("SELECT COUNT(*) FROM oms_order o WHERE o.status = 0"
                    + " AND IFNULL(o.order_type, 0) = 0 AND o.create_time < ?", boundary);
            return v == null ? 0L : ((Number) v).longValue();
        }

        @Override
        public Integer stockLockStock(long skuId) throws SQLException {
            Object v = scalar("SELECT IFNULL(lock_stock, 0) FROM pms_sku_stock WHERE id = ?", skuId);
            return v == null ? null : ((Number) v).intValue();
        }

        @Override
        public long stockInflight(long skuId) throws SQLException {
            // 不复用 portal 的 DAO：共用一份 SQL 等于让被测实现自证，写入条件写错时这里会跟着错
            Object v = scalar("SELECT IFNULL(SUM(i.product_quantity), 0) FROM oms_order_item i"
                    + " JOIN oms_order o ON o.id = i.order_id"
                    + " WHERE o.status = 0 AND IFNULL(o.delete_status, 0) = 0 AND i.product_sku_id = ?", skuId);
            return v == null ? 0L : ((Number) v).longValue();
        }

        @Override
        public java.util.List<Long> orderItemSkus(long orderId) throws SQLException {
            java.util.List<Long> out = new java.util.ArrayList<>();
            try (java.sql.Connection con = dataSource.getConnection();
                 java.sql.PreparedStatement ps = con.prepareStatement(
                         "SELECT DISTINCT i.product_sku_id FROM oms_order_item i"
                                 + " WHERE i.order_id = ? AND i.product_sku_id IS NOT NULL"
                                 + " ORDER BY i.product_sku_id")) {
                ps.setLong(1, orderId);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getLong(1));
                    }
                }
            }
            return out;
        }

        @Override
        public java.util.Map<String, Object> orderReceiveState(long orderId) throws SQLException {
            try (java.sql.Connection con = dataSource.getConnection();
                 java.sql.PreparedStatement ps = con.prepareStatement(
                         "SELECT status, IFNULL(confirm_status, 0) AS confirm_status, receive_time"
                                 + " FROM oms_order WHERE id = ?")) {
                ps.setLong(1, orderId);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("status", rs.getLong("status"));
                    m.put("confirm_status", rs.getLong("confirm_status"));
                    m.put("receive_time", rs.getTimestamp("receive_time"));
                    return m;
                }
            }
        }

        @Override
        public java.util.Map<String, Object> orderVisibilityState(long orderId) throws SQLException {
            try (java.sql.Connection con = dataSource.getConnection();
                 java.sql.PreparedStatement ps = con.prepareStatement(
                         "SELECT delete_status, status FROM oms_order WHERE id = ?")) {
                ps.setLong(1, orderId);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("delete_status", rs.getLong("delete_status"));
                    m.put("status", rs.getLong("status"));
                    return m;
                }
            }
        }

        @Override
        public java.util.Map<String, Object> returnApplyState(long applyId) throws SQLException {
            try (java.sql.Connection con = dataSource.getConnection();
                 java.sql.PreparedStatement ps = con.prepareStatement(
                         "SELECT a.status, a.handle_man, a.return_amount, o.pay_amount"
                                 + " FROM oms_order_return_apply a LEFT JOIN oms_order o ON o.id = a.order_id"
                                 + " WHERE a.id = ?")) {
                ps.setLong(1, applyId);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("status", rs.getLong("status"));
                    m.put("handle_man", rs.getString("handle_man"));
                    m.put("return_amount", rs.getBigDecimal("return_amount"));
                    m.put("pay_amount", rs.getBigDecimal("pay_amount"));
                    return m;
                }
            }
        }

        @Override
        public java.util.Map<String, Object> refundStatusState(long applyId) throws SQLException {
            try (java.sql.Connection con = dataSource.getConnection();
                 java.sql.PreparedStatement ps = con.prepareStatement(
                         "SELECT IFNULL(refund_status, 0) AS refund_status, refund_trade_no"
                                 + " FROM oms_order_return_apply WHERE id = ?")) {
                ps.setLong(1, applyId);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("refund_status", rs.getLong("refund_status"));
                    m.put("refund_trade_no", rs.getString("refund_trade_no"));
                    return m;
                }
            }
        }

        @Override
        public java.util.Map<String, Object> refundExecutionState(long applyId) throws SQLException {
            try (java.sql.Connection con = dataSource.getConnection();
                 java.sql.PreparedStatement ps = con.prepareStatement(
                         "SELECT IFNULL(refund_status, 0) AS refund_status, order_id"
                                 + " FROM oms_order_return_apply WHERE id = ?")) {
                ps.setLong(1, applyId);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("refund_status", rs.getLong("refund_status"));
                    m.put("order_id", rs.getObject("order_id") == null ? null : rs.getLong("order_id"));
                    return m;
                }
            }
        }

        @Override
        public java.util.Map<String, Object> couponQuotaState(long couponId) throws SQLException {
            try (java.sql.Connection con = dataSource.getConnection();
                 java.sql.PreparedStatement ps = con.prepareStatement(
                         "SELECT c.count, c.receive_count,"
                                 + " (SELECT COUNT(*) FROM sms_coupon_history h WHERE h.coupon_id = c.id)"
                                 + " AS history_rows FROM sms_coupon c WHERE c.id = ?")) {
                ps.setLong(1, couponId);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("count", rs.getLong("count"));
                    m.put("receive_count", rs.getLong("receive_count"));
                    m.put("history_rows", rs.getLong("history_rows"));
                    return m;
                }
            }
        }

        @Override
        public Integer protectedEvidenceLockStock(long skuId) throws SQLException {
            Object v = scalar("SELECT IFNULL(lock_stock, 0) FROM pms_sku_stock WHERE id = ?", skuId);
            return v == null ? null : ((Number) v).intValue();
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

        /** 单列多行读数；与 {@link #scalar} 相同，参数值一律走占位符。 */
        private List<Long> scalars(String sql, Object... args) throws SQLException {
            try (Connection c = dataSource.getConnection();
                 PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    List<Long> out = new ArrayList<>();
                    while (rs.next()) {
                        Object v = rs.getObject(1);
                        out.add(v == null ? null : ((Number) v).longValue());
                    }
                    return out;
                }
            }
        }
    }
}
