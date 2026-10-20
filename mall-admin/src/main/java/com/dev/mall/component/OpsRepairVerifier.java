package com.dev.mall.component;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.constant.SeckillKeyUtil;
import com.dev.mall.feign.SearchIndexClient;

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

    /**
     * 🔴 R3（B-05）：V6「本次执行审计存在」**不参与判定**的注记（随读数一起落 `verify_result`）。
     *
     * <p>为什么恒真：`exec:{executionId}:attempt:0` 这一行由网关在**受理事务**（⑧）里必写，
     * 而验证（⑫）永远在它之后 ⇒ `auditCount(executionId) ≥ 1` 永远成立，拿它当门槛等于没有门槛。
     * 本次执行的绑定靠各动作**自己的业务读数**（V1/V2/V4/V5、D1、E1/E2、S1、W1 等），不靠这一格。
     */
    private static final String V6_NOTE_KEY = "verdict";
    private static final String V6_NOTE_TEXT = "不参与判定（受理审计恒存在；本次绑定靠该动作自己的业务读数）";

    public static final String ACTION_RECONCILE_SECKILL_STOCK = "reconcile_seckill_stock";
    public static final String ACTION_REPLAY_ES_SYNC_FAILURE = "replay_es_sync_failure";
    public static final String ACTION_RUN_TIMEOUT_CANCEL_SWEEP = "run_timeout_cancel_sweep";
    /** G-1（MO-M12a-1/M12a-2）：已支付订单收口，判定集 **C1**（订单 status=4）。 */
    public static final String ACTION_CLOSE_PAID_ORDER = "close_paid_order";
    /** C-1（MO-M11-6b / D104-1）：库存锁定账修复，判定集 **L1/E**。 */
    public static final String ACTION_RECONCILE_STOCK_LOCK_LEDGER = "reconcile_stock_lock_ledger";

    public static final String ACTION_RECONCILE_ORDER_STOCK_DELTA = "reconcile_order_stock_delta";

    public static final String ACTION_RECEIVE_STATUS = "reconcile_receive_status";
    /**
     * 🔴 MO-WRAP-R1：D-4 券配额回写。补它是因为**本批现场遇到真事故** —— 执行真的把券账改对了
     * （`count 94→92 / receive 6→8`，drift 归零），但验证器没有这个动作的分支 ⇒ 落默认
     * `INCONCLUSIVE` ⇒ 计划被判 `ESCALATED(9)`。**"执行成功"与"验证认不认"是两件事**，
     * ⛔ 别以为写了执行器就够了。
     */
    public static final String ACTION_RECONCILE_COUPON_QUOTA = "reconcile_coupon_quota";
    /** 🔴 MO-WRAP-R1：A-5 恢复可见性（同批补的第二个执行口）。 */
    public static final String ACTION_RESTORE_ORDER_VISIBILITY = "restore_order_visibility";
    /** 🔴 MO-WRAP-W3：D-1 处理退货申请（确认退货 0→1）。 */
    public static final String ACTION_HANDLE_RETURN_APPLY = "handle_return_apply";
    /** 🔴 MO-WRAP-W4：B-4 退款结果对账（通道权威读数回填）。 */
    public static final String ACTION_RECONCILE_REFUND_STATUS = "reconcile_refund_status";
    /** 🔴 MO-WRAP-W5：B-3 执行已批准的退款（本地桩形状档；enabled 保持 false）。 */
    public static final String ACTION_EXECUTE_APPROVED_REFUND = "execute_approved_refund";
    /** 🔴 证据行（AGENTS.md §2）：这两行的 {@code lock_stock} 是改前无守卫 SQL 的一手证据，判定集 E 钉死其值。 */
    static final long EVIDENCE_SKU_A = 98L;
    static final int EVIDENCE_LOCK_A = -24;
    static final long EVIDENCE_SKU_B = 102L;
    static final int EVIDENCE_LOCK_B = -8;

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

        /**
         * `reconcile_coupon_quota` 的读数：券模板的 `count` / `receive_count` 与 `sms_coupon_history` 行数。
         * 行不存在 ⇒ {@code null} ⇒ INCONCLUSIVE（⛔ 不许把"查不到"当成"已修好"）。
         */
        java.util.Map<String, Object> couponQuotaState(long couponId) throws SQLException;

        /**
         * `restore_order_visibility` 的读数：订单的 `delete_status` 与 `status`。
         * 行不存在 ⇒ {@code null} ⇒ INCONCLUSIVE。
         */
        java.util.Map<String, Object> orderVisibilityState(long orderId) throws SQLException;

        /**
         * `handle_return_apply` 的读数：申请单的 `status` / `handle_man` / `return_amount` 与
         * 其订单的 `pay_amount`（金额门独立复核）。行不存在 ⇒ {@code null} ⇒ INCONCLUSIVE。
         */
        java.util.Map<String, Object> returnApplyState(long applyId) throws SQLException;

        /**
         * `reconcile_refund_status` 的读数：申请单的 `refund_status` 与 `refund_trade_no`。
         * 行不存在 ⇒ {@code null} ⇒ INCONCLUSIVE。
         */
        java.util.Map<String, Object> refundStatusState(long applyId) throws SQLException;

        /**
         * `execute_approved_refund` 的读数：申请单的 `refund_status` 与 `order_id`
         * （券回退判定要用订单号）。行不存在 ⇒ {@code null} ⇒ INCONCLUSIVE。
         */
        java.util.Map<String, Object> refundExecutionState(long applyId) throws SQLException;

        /**
         * `reconcile_seckill_stock` 的 S1 左读数：Redis 里该场次商品余量键的当前值
         * （键不存在 / 非数字 ⇒ {@code null}，与 admin 侧 `readRemaining` 同口径）。
         * 🔴 键名由 `SeckillKeyUtil.stock(namespace, sessionId, productId)` 现算（唯一实现，⛔ 各拼一份）。
         */
        Integer seckillRedisRemaining(long seckillGoodsId) throws Exception;

        /**
         * S1 右读数：DB 侧应然余量 = 场次可售量 − 未取消已购量（口径与 admin `selectStockView` 一致）。
         * ⛔ 不复用 admin 的 DAO（验证器独立重算，防「改一处两边一起漂」）。
         */
        Integer seckillDbRemaining(long seckillGoodsId) throws SQLException;

        /** V6：本次动作留下的**动作自身审计行**（`oms_seckill_stock_audit`，`mode=RECONCILE`）行数。 */
        long seckillReconcileAuditCount(long seckillGoodsId) throws SQLException;

        /**
         * `replay_es_sync_failure` 的 E1：ES 同步失败账里**还挂着多少 PENDING**（注册表 `verifier` 的
         * 「失败账清零读数」）。清零 = 重放链已把欠账全部销掉。
         *
         * <p>🆕 MO-M11card3：「ES `docs.count`」那半句已由 **E2**（`esSyncResolvedProductIds` +
         * `esExistingDocIds`）落地 —— 后者走 `mall-search` 的只读对账口（用户授权扩契约）。
         *
         * <p>🔴 R3（B-06）：**必须按本次执行窗口取**（`create_time ≤ execution.create_time`）。原实现是
         * 全局 {@code COUNT(*)} ⇒ 执行之后新欠下的行会把 E1 永久压成 false（与本次执行无关）⇒ 每次验证都
         * 判 INCONCLUSIVE/ESCALATED。窗口 = 重放启动那一刻的欠账，才是这次动作该销的对象。
         */
        long esSyncPendingCount(long executionId) throws SQLException;

        /**
         * `replay_es_sync_failure` 的 E2 左读数：**本次执行窗口内被销账的商品 id**
         * （`replay_time` 起于该执行行的 `create_time`，放宽 5 s 防 DATETIME(0) 秒截断）。
         */
        List<Long> esSyncResolvedProductIds(long executionId) throws SQLException;

        /**
         * E2 右读数：这批 id 里**在 ES 里有文档**的那些 —— 🔴 跨服务只读口
         * （`mall-search` 的 `GET /internal/esProduct/exists`，MO-M11card3 用户授权扩契约）。
         * 读不到成功信封 ⇒ 抛（⇒ 上层 INCONCLUSIVE，⛔ 不把「读不到」当成「ES 里没有」）。
         */
        Set<Long> esExistingDocIds(List<Long> ids) throws Exception;

        /**
         * `run_timeout_cancel_sweep` 的 W1 界：**本次执行行的 `create_time`** —— 它 ≤ 扫描时刻（网关先落执行行
         * 再发起执行口）⇒ 以它为界取到的「应超时未关」集合是**扫描集合的子集**，判据不会因「新越界的单」误报。
         */
        Timestamp executionCreateTime(long executionId) throws SQLException;

        /** W1 的窗宽：`oms_order_setting.normal_order_overtime`（分钟）；读不到 ⇒ 上层 INCONCLUSIVE。 */
        Integer normalOrderOvertime() throws SQLException;

        /** W1 右读数：以 {@code boundary} 为界的「应超时未关」单数（0 = 该窗口已扫干净）。 */
        long overdueUnclosedOrderCount(Timestamp boundary) throws SQLException;

        /**
         * C-1（{@code reconcile_stock_lock_ledger}）的 L1 左读数：该 SKU 的 {@code lock_stock} 现值。
         * 行不存在 ⇒ {@code null}（⇒ 上层 INCONCLUSIVE，⛔ 不把「读不到」当成「账面没问题」）。
         */
        Integer stockLockStock(long skuId) throws SQLException;

        /**
         * L1 右读数：**Σ在途**（该 SKU 名下未支付未删除订单行的量之和）。
         * 🔴 由本验证器**独立重算**（裸 JDBC），⛔ 不复用 portal 的 DAO —— 两边共用一份 SQL 就等于「用被测件自证」：
         * 写口口径写错时这里跟着错、判定集照样绿。谓词与 admin 只读对账口逐字同源
         * （{@code status=0 AND IFNULL(delete_status,0)=0}，秒杀单同样落 oms_order/oms_order_item）。
         */
        long stockInflight(long skuId) throws SQLException;

        /**
         * 卡 A-4（{@code reconcile_receive_status}）的 R1/R2 读数：订单的
         * {@code status / confirm_status / receive_time}（行不存在 ⇒ {@code null}）。
         * 🔴 独立重算（裸 JDBC），⛔ 不复用 portal DAO —— 与 7f-G 同一条纪律。
         */
        java.util.Map<String, Object> orderReceiveState(long orderId) throws SQLException;

        /**
         * C-3（{@code reconcile_order_stock_delta} 写半）的 L1 读数对象：该订单名下的 sku 清单
         * （去重升序；无商品行的订单 ⇒ 空清单）。驱动表 = {@code oms_order_item}
         * （⇔ 只读复算半的 {@code selectOrderStockDeltaRows} 同源取行，⛔ 不复用 portal DAO —— 验证器独立重算）。
         */
        java.util.List<Long> orderItemSkus(long orderId) throws SQLException;

        /**
         * E：证据行（sku 98 / 102）的 {@code lock_stock} 现值。行不存在 ⇒ {@code null} ⇒ INCONCLUSIVE。
         * 🔴 钉**绝对值**而不是钉「仍是负数」：负值也会被别的手法改数，而这两行存在的意义就是那几个数
         * （-24 / -8，AGENTS.md §2）—— 一旦被改动，证据就没了，判 FAILED 让人来看。
         */
        Integer protectedEvidenceLockStock(long skuId) throws SQLException;
    }

    private final Readings readings;

    @Autowired
    public OpsRepairVerifier(DataSource dataSource, StringRedisTemplate redisTemplate,
                             @Value("${redis.database}") String namespace, SearchIndexClient searchIndexClient) {
        this(new JdbcReadings(dataSource, redisTemplate, namespace, searchIndexClient));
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
        if (ACTION_RECONCILE_SECKILL_STOCK.equals(action)) {
            return verifySeckillStock(targetId, executionId);
        }
        if (ACTION_REPLAY_ES_SYNC_FAILURE.equals(action)) {
            return verifyEsSyncReplay(executionId);
        }
        if (ACTION_RUN_TIMEOUT_CANCEL_SWEEP.equals(action)) {
            return verifyTimeoutCancelSweep(executionId);
        }
        if (ACTION_RECONCILE_STOCK_LOCK_LEDGER.equals(action)) {
            return verifyStockLockLedger(targetId);
        }
        if (ACTION_RECONCILE_ORDER_STOCK_DELTA.equals(action)) {
            return verifyOrderStockDelta(targetId);
        }
        if (ACTION_RECEIVE_STATUS.equals(action)) {
            return verifyReceiveStatus(targetId);
        }
        if (ACTION_RECONCILE_ORDER_PAYMENT.equals(action)) {
            return verifyOrderPayment(targetId, executionId, idempotencyKey);
        }
        if (ACTION_CLOSE_PAID_ORDER.equals(action)) {
            return verifyPaidOrderClosed(targetId);
        }
        if (ACTION_RECONCILE_COUPON_QUOTA.equals(action)) {
            return verifyCouponQuota(targetId);
        }
        if (ACTION_RESTORE_ORDER_VISIBILITY.equals(action)) {
            return verifyRestoreVisibility(targetId);
        }
        if (ACTION_HANDLE_RETURN_APPLY.equals(action)) {
            return verifyHandleReturnApply(targetId, executionId);
        }
        if (ACTION_RECONCILE_REFUND_STATUS.equals(action)) {
            return verifyRefundStatus(targetId);
        }
        if (ACTION_EXECUTE_APPROVED_REFUND.equals(action)) {
            return verifyExecuteApprovedRefund(targetId);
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
            Map<String, Object> v6a = new LinkedHashMap<>();
            v6a.put("audits", audits);
            v6a.put(V6_NOTE_KEY, V6_NOTE_TEXT);
            // 🔴 R3（B-05）：V6 **不参与判定** —— `exec:{id}:attempt:0` 由网关在受理事务里必写，
            //    验证必然发生在它之后 ⇒ 这一格恒为真，拿它当门槛等于没有门槛。本次绑定靠 V1/V2/V4/V5。
            rs.add(new InvariantReading("V6", audits >= 1L, v6a));

            boolean all = v1 && v2 && v4 && v5;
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
            Map<String, Object> v6a = new LinkedHashMap<>();
            v6a.put("audits", audits);
            v6a.put(V6_NOTE_KEY, V6_NOTE_TEXT);
            // 🔴 R3（B-05）：V6 不参与判定（同 `verifyOrderPayment` 的理由）。
            rs.add(new InvariantReading("V6", audits >= 1L, v6a));

            return new Result(d1 ? VERIFIED : FAILED, rs);
        } catch (SQLException e) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 判定集 S1/V6（秒杀余量重推，`reconcile_seckill_stock`，L1；注册表 `verifier` = 「CAS 重推后
     * Redis↔DB 两侧读数相等 + 审计行留下」）。
     *
     * <p>S1 = Redis 余量 == DB 应然余量（场次可售量 − 未取消已购量）——「两侧读数相等」；
     * V6 = 本次动作**自己**写的 `oms_seckill_stock_audit(mode=RECONCILE)` 行存在 ——「审计行留下」。
     * ⚠️ 边界如实标注：admin 侧 `reconcile` 在「Redis 已等于目标」时**提前返回、不写审计**
     * （见 `SeckillStockAdminServiceImpl#reconcile`）⇒ 该形态下 V6 会判 fail（本判定集把「没真推」记成未生效，
     * ⛔ 不把「本就没动」美化成本次修复成功）；读不到权威读数（Redis/SQL 异常）⇒ INCONCLUSIVE。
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
            // Redis 读失败（连不上/超时）与 SQL 读失败同口径：不可确认（⛔ 不当作通过、也不当作失败）
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 判定集 E1/V6（ES 失败账重放，`replay_es_sync_failure`，L1）。
     *
     * <p>🔴 <b>本动作是**异步**的</b>（关键一手读数）：执行口 `replayPending` 只把 PENDING 商品**入队**就返回
     * （`ProductIndexSyncServiceImpl#replayPending:161-177`），真正的销账发生在 `es-index-sync` 线程的
     * `syncOne` 里（成功才 `resolveByProduct` 标 `RESOLVED`）⇒ **执行口返回瞬间库侧逐字节未变**。
     * 因此本判定集在「刚执行完」这一刻通常读得出 `PENDING>0` ⇒ `INCONCLUSIVE`，由**网关**判为「未排空」
     * （见 `OpsRepairGateway` 的同步/异步分流：不落终态，交恢复扫描轮询收口）。
     *
     * <p>E1 = 失败账 `PENDING` 清零（注册表 `verifier` 的「失败账清零」半句）；
     * **E2 = 本次窗口内被销账的商品，其 ES 文档都在位**（注册表那句话的「ES `docs.count`」半句 —— 🆕 本批
     * 用户授权扩了 `mall-search` 只读契约才落得下）；V6 = 本次执行的网关审计行存在。
     *
     * <p>🔴 <b>E1 未过 ⇒ `INCONCLUSIVE`（⛔ 不是 `FAILED`）</b>：账还挂着 PENDING，**既可能是异步链还在跑、
     * 也可能是它永久失败** —— 这一刻分不开 ⇒ 按 02 §3.5 的口径只能记「不可确认」，由网关的异步分流续租轮询。
     * 而 **E2 未过（账已清零、却查不到 ES 文档）是真失败** ⇒ `FAILED`（终态）—— 那正是「销了账但索引没落地」
     * 的实现缺陷，⛔ 不化成「不可确认」。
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
            // 🔴 R3（B-05）：V6 **不参与判定**（见 V6_NOTE_TEXT 的说明）。
            rs.add(new InvariantReading("V6", audits >= 1L, v6a));

            // E2 只在账已清零那一刻才有意义（否则「该查哪些商品」本身还不成立）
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
            // 读不到权威读数（DB / ES 对账口）⇒ 不可确认（异步动作下还会被网关当「未排空」续租轮询）
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 判定集 W1/V6（超时关单扫描，`run_timeout_cancel_sweep`，L1；注册表 `verifier` = 「扫描计数 == 库中
     * 应超时未关集合；逐单 status 0→4 行数可复算」的**库侧可判形式**）。
     *
     * <p>本动作是**批量**（无单订单目标）：`execution.order_id` 落 NULL ⇒ 本判定集只吃 `executionId`。
     *
     * <p><b>W1 = 「应超时未关」集合在本轮窗口内清零</b>：重跑扫描谓词
     * （{@code status=0 AND IFNULL(order_type,0)=0 AND create_time < 界}），界 = **本次执行行 create_time 往前
     * {@code oms_order_setting.normal_order_overtime} 分钟**。
     * 🔴 界的取法及理由（为什么要拿执行行的时间而不是「现在」）：执行行由网关在扫描**之前**落 ⇒
     * {@code execution.create_time ≤ 扫描时刻} ⇒ 本判定集取的集合**是扫描集合的子集** ⇒ 扫描真成功 ⇒ 残余必为 0；
     * 反过来，扫描之后才越界的单**不进**本集合 ⇒ ⛔ 不会把「新到期的单」误判成「没扫干净」。
     * 残余 &gt; 0 = 真有单没被关掉（例如它账实不符被 {@code REQUIRES_NEW} 回滚）⇒ FAILED（有牙）。
     *
     * <p>V6 = 本次执行的网关审计行存在（形制同其余动作）。读不到权威读数（SQL 异常 / 缺设置行 /
     * 执行行不存在）⇒ INCONCLUSIVE（⛔ 不当作通过、也不当作失败）。
     */
    private Result verifyTimeoutCancelSweep(long executionId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            Timestamp executedAt = readings.executionCreateTime(executionId);
            Integer overtime = readings.normalOrderOvertime();
            if (executedAt == null || overtime == null || overtime <= 0) {
                // 缺界/缺窗宽 ⇒ 不可确认（⛔ 不拿「读不到」当「扫干净了」）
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
            // 🔴 R3（B-05）：V6 **不参与判定**（见 V6_NOTE_TEXT 的说明）。
            rs.add(new InvariantReading("V6", audits >= 1L, v6a));

            return new Result(w1 ? VERIFIED : FAILED, rs);
        } catch (SQLException e) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 判定集 **L1/E**（库存锁定账修复，{@code reconcile_stock_lock_ledger}，L2；注册表 {@code verifier} =
     * 「重算值 == Σ在途单量；前后对账差值可复算；证据行未被触碰」的**库侧可判形式**）。
     *
     * <p><b>L1 = 该 SKU 的 {@code lock_stock} 现在逐字等于 Σ在途</b>（本验证器独立重算，见
     * {@link Readings#stockInflight(long)} 的理由）。🔴 并发下单会让这一格在「修复成功后、验证之前」红一次
     * —— 方向是**保守**的（⛔ 不会假绿：真有偏差才红，误红由人工/下一轮处置），与 W1 的「一轮没扫完也算 FAILED」
     * 同口径。
     *
     * <p><b>E = 证据行 sku 98/102 的 {@code lock_stock} 仍是 -24 / -8</b>。本动作按注册表 {@code preconditions}
     * 必须硬拒这两行；把 E 放进判定集而不是只写在 SQL 注释里，是因为「摘掉 WHERE 里那道硬拒」这种失效
     * ⛔ 靠 L1 一格根本测不出来（L1 看的是被修的那个 SKU）。
     *
     * <p>读不到行（SKU 不存在 / 证据行不在库里 / SQL 异常）⇒ INCONCLUSIVE（⛔ 不当通过、也不当失败）。
     * 本动作是**非订单粒度**目标 ⇒ {@code targetId} 就是 {@code pms_sku_stock.id}（网关把 {@code params.sku_id}
     * 冻结进 {@code execution.order_id} 那一列，与 C-2 的 {@code relation_id} 同族）。
     */
    /**
     * G-1 判定集（{@code close_paid_order}）—— **C1**：订单 `status=4`（已关闭）。
     *
     * <p>🔴 只看库读数、⛔ 不看 portal 的 HTTP 响应（验证分离，同 V1~V6 的口径）；
     * 读不到权威读数 = INCONCLUSIVE（⇒ 上层转 ESCALATED，⛔ 当通过）。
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

    /** 判定集 R1/R2（收货状态修复，卡 A-4 执行件 MO-A4）。 */
    /**
     * 判定集（券配额对账，`reconcile_coupon_quota`，L2）：
     * <ul>
     *   <li><b>Q1</b> `drift = receive_count − history_rows` 必须归零（账实相符才是"修好了"）；</li>
     *   <li><b>Q2</b> 剩余 `count ≥ 0`（负剩余 = 凭空多出一个发券口子，⛔ 一律判失败）。</li>
     * </ul>
     * 🔴 刻意**不判"总量守恒"**：守恒是 portal 写入口径（`count+receive` 不变），验证侧只看**结果可不可信**——
     * 把写入实现细节抄进验证器，等于让两边一起错还互相背书。
     */
    /**
     * 判定集（恢复可见性，`restore_order_visibility`，L2）：
     * <ul>
     *   <li><b>V1</b> `delete_status` 已归 0（订单重新可见）；</li>
     *   <li><b>V2</b> `status` 仍在 {1,2} —— **⛔ 没被顺手动过**。这一条是本动作的核心纪律：
     *       "只回滚可见性"意味着状态位不许被试手改，V2 就是防那个的。</li>
     * </ul>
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
     * 判定集（处理退货申请，`handle_return_apply`，L2）：
     * <ul>
     *   <li><b>V1</b> 申请单 `status` 已到 1（确认退货生效）；</li>
     *   <li><b>V2</b> `handle_man` == {@code ops:<executionId>} —— **由本次受控执行写**；
     *       ⛔ 后台人工口写的 handle_man 是操作人名，不该被这个动作的验证器认作自己的产物；</li>
     *   <li><b>V3</b> `return_amount` >0 且 ≤ 订单 `pay_amount`（金额门独立复核 —— 执行器已有一道，
     *       这里是第二道；两层口径互相独立，谁失效都不会互相背书）。</li>
     * </ul>
     */
    private Result verifyHandleReturnApply(long applyId, long executionId) {
        List<InvariantReading> rs = new ArrayList<>();
        try {
            Map<String, Object> st = readings.returnApplyState(applyId);
            if (st == null) {
                return new Result(INCONCLUSIVE, rs);
            }
            long status = ((Number) st.get("status")).longValue();
            String handleMan = (String) st.get("handle_man");
            java.math.BigDecimal amount = (java.math.BigDecimal) st.get("return_amount");
            java.math.BigDecimal payAmount = (java.math.BigDecimal) st.get("pay_amount");
            Map<String, Object> v1a = new LinkedHashMap<>();
            v1a.put("apply_id", applyId);
            v1a.put("status", status);
            v1a.put("expect", 1);
            rs.add(new InvariantReading("V1", status == 1L, v1a));
            String expectMan = "ops:" + executionId;
            Map<String, Object> v2a = new LinkedHashMap<>();
            v2a.put("handle_man", handleMan);
            v2a.put("expect", expectMan);
            rs.add(new InvariantReading("V2", expectMan.equals(handleMan), v2a));
            boolean amountOk = amount != null && amount.signum() > 0
                    && payAmount != null && amount.compareTo(payAmount) <= 0;
            Map<String, Object> v3a = new LinkedHashMap<>();
            v3a.put("return_amount", amount);
            v3a.put("pay_amount", payAmount);
            v3a.put("expect", ">0 且 ≤ pay_amount");
            rs.add(new InvariantReading("V3", amountOk, v3a));
            return new Result(status == 1L && expectMan.equals(handleMan) && amountOk ? VERIFIED : FAILED, rs);
        } catch (SQLException ex) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

    /**
     * 判定集（退款结果对账，`reconcile_refund_status`，L2）：
     * <ul>
     *   <li><b>V1</b> `refund_status` 已收敛出终态（1 成功 / 2 通道明确说没退成）——不再是"已发起未知(0)"；
     *   <li><b>V2</b> `refund_trade_no` 非空（通道权威读数按幂等号取，无号 = 没查过）。</li>
     * </ul>
     * 🔴 `refund_status` 仍是 0 ⇒ **INCONCLUSIVE**（通道说"不清"是本动作的合法终态，注册表
     * recovery_policy 逐字「查不到 ⇒ 保持 unknown（不猜）」）——⛔ 不落 FAILED 也不落 VERIFIED。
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
     * 判定集（执行已批准的退款，`execute_approved_refund`，本地桩形状档）：
     * <ul>
     *   <li><b>V1</b> `refund_status` == 1（markRefundSuccessOnce 的 CAS 只允许成功一次）；</li>
     *   <li><b>V2</b> 该订单名下**已无未归还的已核销券**（`unreturnedCouponCount == 0` —— 退款成功收口
     *       {@code markRefunded} 的券回退那半；无券订单天然 0，不算假绿）。</li>
     * </ul>
     * 🔴 **积分冲销没有 V3**：冲销是 `ums_member.integration/growth` 的纯增量直写、**无明细账**
     * （D-5 同根）⇒ 无独立可验读数，⛔ 硬凑一格只能抄写口的动作列表自证。偏差已记进注册表 verifier 格。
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
            // 🔴 R0-B01：unknown(0) = 还没看到结果（执行口可能已提交而响应丢失）⇒ 不可确认。
            //    ⛔ 判 FAILED 会把"钱可能已退"写成"未生效"；与 verifyRefundStatus 的同口径分支一致。
            if (refundStatus == 0L) {
                return new Result(INCONCLUSIVE, rs);
            }
            return new Result(refundStatus == 1L && couponOk ? VERIFIED : FAILED, rs);
        } catch (Exception ex) {
            return new Result(INCONCLUSIVE, rs);
        }
    }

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
            // R1：订单已到「已收货」（status=3）
            boolean r1 = status == 3L;
            Map<String, Object> r1a = new LinkedHashMap<>();
            r1a.put("order_id", orderId);
            r1a.put("status", status);
            r1a.put("expect", 3);
            rs.add(new InvariantReading("R1", r1, r1a));
            // R2：收货完成位齐（confirm_status=1 且 receive_time 非空）—— 注册表 verifier 的「完成态」读数形状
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
                // 证据行本身不在库里 ⇒ 「有没有被触碰」无从判 ⇒ 不可确认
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
     * 判定集 L1/E（逐单库存偏差修复，C-3 写半 MO-M11-6c）。
     *
     * <p>L1 = 该单每个 sku 的 {@code lock_stock} == 该 sku 的 Σ在途（独立重算，谓词与只读口逐字同源）。
     * 单里没有商品行 ⇒ L1 没有读数对象 ⇒ INCONCLUSIVE（⛔ 不当作通过）。E = 证据行绝对值未被触碰（同 C-1）。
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
                    continue;   // 证据行不参与 L1（E 那条单独钉绝对值）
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
            // 🔴 R3（B-07）：只剩证据 SKU 的订单 ⇒ 循环一次都没比 ⇒ 原实现把 `true && 空` 念成 L1 通过
            //    （空真）。空集合不是"账实相符"，是"这单没有可判对象" ⇒ INCONCLUSIVE，⛔ 不入成功分子。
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
    /** 默认读数实现：ops_ 与 oms_ 表裸 JDBC 只读，值一律走占位符（形制照 OpsIncidentController）。 */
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

        @Override
        public Integer seckillRedisRemaining(long seckillGoodsId) throws SQLException {
            // 键名现算：先在 DB 取场次/商品坐标（关联行不存在 ⇒ 无键可言 ⇒ null）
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
                // 与 admin 侧 `readRemaining` 同口径：非数字按「读不出」处理（键存在但值坏 = 两侧必不等）
                return null;
            }
        }

        @Override
        public Integer seckillDbRemaining(long seckillGoodsId) throws SQLException {
            // 验证器独立重算（⛔ 不复用 admin DAO）：可售量 − 未取消已购量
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
            // 🔴 R3（B-06）：只数**本次执行启动那一刻已存在的欠账**（execution.create_time 之前落的行）。
            //    全局 COUNT(*) 会把执行之后新欠下的行也压进来 ⇒ E1 永远不为 0（与本次动作无关）。
            Object v = scalar("SELECT COUNT(*) FROM pms_es_sync_fail_log f"
                    + " WHERE f.status = 'PENDING' AND f.create_time <= (SELECT e.create_time"
                    + " FROM ops_repair_execution e WHERE e.id = ?)", executionId);
            return v == null ? 0L : ((Number) v).longValue();
        }

        @Override
        public List<Long> esSyncResolvedProductIds(long executionId) throws SQLException {
            // 本次执行窗口内被销账的商品：replay_time 起于该执行行的 create_time（放宽 5 s 防 DATETIME(0) 秒截断）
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
                // 🔴 读不到权威读数 ⇒ 抛 ⇒ 上层 INCONCLUSIVE（⛔ 不把「对账口没答上」当成「ES 里没有」）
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
            // 与 `PortalOrderDao.xml#getTimeOutOrders` 同谓词（⛔ 独立重算，不复用 portal DAO）；
            // 界由调用方算好传进来（⛔ 不在 SQL 里用 NOW()，否则判定集就不是「以执行行为界」了）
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
            // ⛔ 不复用 portal 的 DAO：验证器独立重算（两边共用一份 SQL = 用被测件自证，写口口径写错时这里跟着错）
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

        /** 单列多行读数（形制同 {@link #scalar} 的占位符纪律：值一律走 {@code ?}）。 */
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
