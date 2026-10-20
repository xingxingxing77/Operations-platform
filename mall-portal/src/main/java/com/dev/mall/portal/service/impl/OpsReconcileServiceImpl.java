package com.dev.mall.portal.service.impl;

import com.dev.mall.portal.domain.RefundContext;
import com.dev.mall.portal.service.OpsReconcileService;
import com.dev.mall.portal.service.OmsPortalOrderService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.CallableStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MO-M6：受控修复执行的 portal 侧实现（`Plan1/04` §B2，动作 `reconcile_order_payment`）。
 *
 * <p><b>事务序</b>（04 §B2 定稿，本类逐句照做）：
 * <pre>
 *   授权锁 ops_lock_execution_auth（DEFINER 过程，`FOR UPDATE` 锁执行行，返回冻结命令字段）
 *   → 回执核验（命中且 digest 匹配 ⇒ IDEMPOTENT_SKIP；不匹配 ⇒ 409 IDEMPOTENCY_KEY_CONFLICT）
 *   → 退款复查 #1（只读）
 *   → 按主键锁订单行 FOR UPDATE
 *   → 以锁后权威读数校验（存在性 / 软删 / status=0 / 金额十进制相等）
 *   → 退款复查 #2（只读）—— 期间出现退款 ⇒ 拒 + 审计
 *   → CAS + 释放锁定库存（复用既有 OmsPortalOrderService#paySuccess 链路）
 *   → 写成功回执 → 提交
 * </pre>
 * 🔴 **零行分类在事务外做** —— 04 §B2 写「无回执 + CAS 0 行（**本次事务已回滚**）⇒ 重读分类」，
 * 所以 CAS 0 行时**抛信号**让事务回滚，由外层读最新状态分类（⛔ 不在回滚前的事务里读，那读不到他方的提交）。
 *
 * <p>🔴 **与卡原设计的一处口径差异（用户 8.10 拍板案 (A)，本批落地）**：卡原想用「锁 `oms_order` 行的统一锁序」保证
 * 「无进行中退款」，但**退款创建路径不拿那把锁**（{@code AlipayRefundServiceImpl} 无 {@code @Transactional}，
 * 只 {@code UPDATE oms_order_return_apply … WHERE refund_trade_no IS NULL}）⇒ 改为
 * 「**两次只读复查 + 检出即拒 + 审计**」：任一次见到 `refund_status ∈ {0,1}` 的进行中退款项即拒
 * （`409 PRECONDITION_FAILED: REFUND_IN_PROGRESS`）并落 `ops_audit_event`。
 * ⚠️ 如实标注：这不是严格互斥（两次复查之间仍有极窄窗口），收益是**零改动既有退款链路**。
 *
 * <p>⛔ 本类不新增任何写 `oms_order` 的路径：改状态与扣库存**全部**走既有 {@code paySuccess}（内含既有 CAS
 * {@code PaymentIdempotentGuard#markPaidById}）；本类只做「卡前校验 + 卡后回执 + 分类」。
 */
@Service
public class OpsReconcileServiceImpl implements OpsReconcileService {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpsReconcileServiceImpl.class);

    static final int PLAN_APPROVED = 4;
    static final int EXECUTING = 1;
    static final int ORDER_PENDING = 0;
    static final int ORDER_PAID = 1;
    static final int ORDER_CLOSED = 4;
    static final int ORDER_INVALID = 5;

    /** 券归还端点只服务这一个动作（冻结列核对用；与网关 `EXECUTORS` 路由表、注册表同名）。 */
    static final String ACTION_RETURN_COUPON_BY_ORDER = "return_coupon_by_order";

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private OmsPortalOrderService portalOrderService;
    /** `return_coupon_by_order`（L1）的写口：既有 `PortalCouponDao.returnUsedCouponByOrder`（条件写、天然幂等）。 */
    @Autowired
    private com.dev.mall.portal.dao.PortalCouponDao portalCouponDao;
    /** `reconcile_stock_lock_ledger`（L2，MO-M11-6b）的三条 SQL：读现值 / 重算 Σ在途 / CAS 回写。 */
    @Autowired
    private com.dev.mall.portal.dao.PortalOrderDao portalOrderDao;
    /** 🔴 B-4（MO-WRAP-W4）：退款查询通道（{@code mall.refund.channel} 选 local 桩 / alipay，两实现互斥）。 */
    @Autowired
    private com.dev.mall.portal.service.refund.RefundChannel refundChannel;
    @Autowired
    private TransactionTemplate transactionTemplate;
    /** 审计专用（**REQUIRES_NEW**）：拒绝路径要把审计留在库外于回滚（04 §B2「⛔ 拒绝≠丢审计」）。 */
    private TransactionTemplate auditTxTemplate;

    @jakarta.annotation.PostConstruct
    void initAuditTx() {
        auditTxTemplate = new TransactionTemplate(transactionManager);
        auditTxTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    /** 拒绝（对应 04 §B2 的 409/404 形状）；由 Controller 转成响应体。 */
    public static class Rejected extends RuntimeException {
        public final int httpStatus;
        public final String code;
        public final List<String> failed;

        Rejected(int httpStatus, String code, List<String> failed, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.code = code;
            this.failed = failed;
        }
    }

    /** CAS 0 行信号：抛出即回滚本次事务（含可能的库存动作），由外层在事务外重读分类。 */
    private static class ZeroRow extends RuntimeException {
        final long orderId;
        final String idemKey;

        ZeroRow(long orderId, String idemKey) {
            this.orderId = orderId;
            this.idemKey = idemKey;
        }
    }

    @Override
    public Outcome reconcile(Request request, String idempotencyKey) {
        if (request == null || request.executionId == null) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("EXECUTION_ID_REQUIRED"), "缺 execution_id");
        }
        try {
            return transactionTemplate.execute(status -> doReconcile(request, idempotencyKey));
        } catch (ZeroRow z) {
            // 🔴 事务已回滚 ⇒ 事务外重读分类（04 §B2 零行分类表）
            return classifyZeroRow(z.orderId, z.idemKey);
        }
    }

    private Outcome doReconcile(Request request, String idempotencyKey) {
        // ① 授权锁：事务内第一步（DEFINER 过程锁 ops_repair_execution 行）
        Map<String, Object> auth = callLockExecutionAuth(request);
        if (auth == null || !truthy(auth.get("auth_ok"))) {
            String reason = auth == null ? "NO_SUCH_EXECUTION" : String.valueOf(auth.get("reason"));
            throw new Rejected(409, "EXECUTION_NOT_AUTHORIZED", List.of(reason),
                    "执行授权未通过：" + reason);
        }
        // 🔴 执行依据 = 冻结返回值（⛔ 请求体同名字段不得覆盖）
        long orderId = longVal(auth.get("frozen_order_id"));
        String idemKey = String.valueOf(auth.get("idempotency_key"));
        String paramsSnapshot = String.valueOf(auth.get("params_snapshot"));
        String frozenAmount = readAmount(paramsSnapshot);
        Integer payType = readPayType(paramsSnapshot);
        String requestDigest = digest(orderId, frozenAmount, request.planId, request.executionId);

        // ② 回执核验（快速路径）
        Map<String, Object> receipt = findReceipt(idemKey);
        if (receipt != null) {
            if (requestDigest.equals(String.valueOf(receipt.get("request_digest")))) {
                return skip(orderId, receipt);
            }
            throw new Rejected(409, "IDEMPOTENCY_KEY_CONFLICT", List.of("REQUEST_DIGEST_MISMATCH"),
                    "同幂等键的内容与首次提交不一致");
        }

        // ③ 退款复查 #1（锁前）
        if (hasRefundInProgress(orderId)) {
            rejectRefundInProgress(orderId, idemKey);
        }

        // ④ 锁订单行 FOR UPDATE（权威读数）
        Map<String, Object> order = lockOrder(orderId);
        if (order == null) {
            throw new Rejected(404, "ORDER_NOT_FOUND", List.of("ORDER_NOT_FOUND"), "订单不存在：" + orderId);
        }
        if (intVal(order.get("delete_status")) == 1) {
            throw new Rejected(409, "SOFT_DELETED", List.of("SOFT_DELETED"), "订单已软删");
        }

        // ⑤ 以锁后权威读数校验（🔴 只校验「可原子保障」的两件：软删与金额。
        //    ⛔ **不在这里预判 status** —— 04 §B2 的零行分类表把「已付/已关/已失效」的判定放在
        //    **CAS 0 行之后**（`status=1`+payment_time ⇒ ALREADY_PAID_OTHER；`status∈{4,5}` ⇒ ORDER_CLOSED），
        //    预判会把「他方已完成」误报成「状态冲突」）
        int status = intVal(order.get("status"));
        BigDecimal orderAmount = new BigDecimal(String.valueOf(order.get("total_amount")));
        if (orderAmount.compareTo(new BigDecimal(frozenAmount)) != 0) {
            // 🔴 金额比较一律用 BigDecimal#compareTo（⛔ 禁浮点）
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("AMOUNT_MISMATCH"),
                    "订单金额 " + orderAmount.toPlainString() + " ≠ 冻结期望 " + frozenAmount);
        }

        // ⑥ 退款复查 #2（锁后）—— 期间出现退款 ⇒ 拒 + 审计
        if (hasRefundInProgress(orderId)) {
            rejectRefundInProgress(orderId, idemKey);
        }

        // ⑦ CAS + 释放锁定库存（复用既有链路；其内部即 markPaidById 主键 CAS）
        //    MO-D104-7b 判据 T4：MallOps 修复口入账要打 ops-repair 源 ⇒ 「修复动作自己留下可查的事件」（细化稿 D7）
        Integer rows = portalOrderService.paySuccess(orderId, payType == null ? 2 : payType,
                com.dev.mall.portal.component.TradeEventRecorder.SOURCE_OPS_REPAIR);
        if (rows == null || rows == 0) {
            throw new ZeroRow(orderId, idemKey);
        }

        // ⑧ 写成功回执（⛔ 只在成功路径提交）
        insertReceipt(idemKey, requestDigest, orderId, frozenAmount);
        return reconciled(orderId);
    }

    // ------------------------------------------------------------------ 券归还（L1 动作，卡 M10 启用段）

    @Override
    public CouponOutcome returnCoupon(Request request, String idempotencyKey) {
        if (request == null || request.executionId == null) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("EXECUTION_ID_REQUIRED"), "缺 execution_id");
        }
        return transactionTemplate.execute(status -> doReturnCoupon(request));
    }

    /**
     * 与 {@link #doReconcile} 共用同一把授权锁；🔴 冻结列 `action` 必须是本动作
     * —— 防「执行 B 却调 A 的端点」（网关侧 `EXECUTORS` 分派之外的**第二道**，服务端自证）。
     */
    private CouponOutcome doReturnCoupon(Request request) {
        Map<String, Object> auth = callLockExecutionAuth(request);
        if (auth == null || !truthy(auth.get("auth_ok"))) {
            String reason = auth == null ? "NO_SUCH_EXECUTION" : String.valueOf(auth.get("reason"));
            throw new Rejected(409, "EXECUTION_NOT_AUTHORIZED", List.of(reason), "执行授权未通过：" + reason);
        }
        String frozenAction = String.valueOf(auth.get("frozen_action"));
        if (!ACTION_RETURN_COUPON_BY_ORDER.equals(frozenAction)) {
            throw new Rejected(409, "ACTION_ENDPOINT_MISMATCH", List.of("ACTION_ENDPOINT_MISMATCH"),
                    "执行行的冻结动作 " + frozenAction + " ≠ 本端点动作 " + ACTION_RETURN_COUPON_BY_ORDER);
        }
        long orderId = longVal(auth.get("frozen_order_id"));
        // 条件写只带 `order_id + use_status=1`（⛔ 不按 member_id/coupon_id 取 get(0)）：重复调用 0 行 = 已归还/本无券
        int rows = portalCouponDao.returnUsedCouponByOrder(orderId);
        CouponOutcome out = new CouponOutcome();
        out.returnedRows = rows;
        out.result = rows > 0 ? "RECONCILED" : "NOTHING_TO_RETURN";
        out.outcomeCode = out.result;
        LOGGER.warn("MallOps 券归还（order_id={}，改动 {} 行，execution_id={}）", orderId, rows, request.executionId);
        return out;
    }

    /**
     * MO-M11-6b（D104-1）：库存锁定账修复口的**执行体**。
     *
     * <p>三步 = 读现值 → 重算 Σ在途 → CAS 回写，全在**一个事务**里。⛔ 不在事务外算目标：那会给并发下单
     * 留窗口（读到 5、期间有人锁走 2、我按 5 写回 = 凭空抹掉别人的在途量）。CAS 的 `expectCurrent`
     * 用的正是本事务刚读到的那一档 ⇒ 中间被别的手法动过账面就 0 行 ⇒ 409，⛔ 拿旧值当成功。
     *
     * <p>🔴 现值已等于 Σ在途 ⇒ 不写、直接回 `ALREADY_CONSISTENT`（重复调用幂等；注册表
     * `recovery_policy=escalate_human` 针对的是「真偏差」，不是「已一致」）。
     */
    @Override
    public StockLockOutcome reconcileStockLockLedger(Long skuId) {
        if (skuId == null) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("SKU_ID_REQUIRED"), "缺 sku_id");
        }
        if (skuId < 1) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("SKU_ID_INVALID"), "sku_id 必须 >= 1：" + skuId);
        }
        // 🔴 证据行第一道（AGENTS.md §2）：98 的 -24、102 的 -8 是改前无守卫 SQL 的一手证据。
        //    SQL 的 WHERE 里还有第二道（PortalOrderDao.xml#casReconcileSkuLockStock）—— 这一道给调用方
        //    看得懂的错误码，那一道给「以后的别的调用路径」兜底，⛔ 不许合并成一道。
        if (skuId == 98L || skuId == 102L) {
            throw new Rejected(409, "EVIDENCE_ROW_PROTECTED", List.of("PROTECTED_EVIDENCE_ROW"),
                    "sku " + skuId + " 的 lock_stock 是一手证据值，本口按 AGENTS.md §2 硬拒");
        }
        return transactionTemplate.execute(status -> doReconcileStockLock(skuId));
    }

    private StockLockOutcome doReconcileStockLock(Long skuId) {
        Integer current = portalOrderDao.selectSkuLockStock(skuId);
        if (current == null) {
            throw new Rejected(404, "SKU_NOT_FOUND", List.of("SKU_NOT_FOUND"), "SKU 不存在：" + skuId);
        }
        int inflight = portalOrderDao.selectSkuInflightQuantity(skuId);
        StockLockOutcome out = new StockLockOutcome();
        out.skuId = skuId;
        out.lockStockBefore = current;
        out.inflight = inflight;
        if (current == inflight) {
            out.result = "ALREADY_CONSISTENT";
            out.outcomeCode = out.result;
            out.updatedRows = 0;
            return out;
        }
        int rows = portalOrderDao.casReconcileSkuLockStock(skuId, inflight, current);
        if (rows == 0) {
            // CAS 0 行 = 读现值之后账面又被动过（或本行是证据行——服务层已拦，这里是第二道兜底）
            throw new Rejected(409, "CONCURRENT_STATE_CHANGE", List.of("CAS_ZERO_ROW"),
                    "锁定账在读取后被改动，本次不回写：sku_id=" + skuId + "，读到 " + current + " 目标 " + inflight);
        }
        out.result = "RECONCILED";
        out.outcomeCode = out.result;
        out.updatedRows = rows;
        LOGGER.warn("MallOps 锁定账回写（sku_id={}，{} → {}，Σ在途={}）", skuId, current, inflight, inflight);
        return out;
    }

    /**
     * MO-D104-3c：券额度补发/回收（守恒回写）。
     *
     * <p>🔴 真源只有一个：{@code sms_coupon_history} 的行数。⛔ 拿账面 {@code receive_count} 复算账面会恒等 0。
     * 两列<b>同笔</b>写、方向相反 ⇒ {@code count + receive_count} 恒定，这一对前后相等就是注册表
     * {@code verifier} 要的「额度守恒」的可读数形态。
     *
     * <p>⚪ 与 2c 那条同口径：方法体只有<b>一枚</b> UPDATE ⇒ 没有可观察的半截现场（MySQL 单语句原子），
     * 读-写之间的窗口由 CAS 双列现值挡，⛔ 不为此再造第二枚写点。
     */
    @Override
    public com.dev.mall.portal.service.OpsReconcileService.CouponQuotaOutcome reconcileCouponQuota(Long couponId) {
        if (couponId == null) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("COUPON_ID_REQUIRED"), "缺 coupon_id");
        }
        if (couponId < 1) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("COUPON_ID_INVALID"), "coupon_id 必须 >= 1：" + couponId);
        }
        Map<String, Object> book = portalCouponDao.selectCouponQuotaBook(couponId);
        if (book == null) {
            throw new Rejected(404, "COUPON_NOT_FOUND", List.of("COUPON_NOT_FOUND"), "券模板不存在：" + couponId);
        }
        int count = ((Number) book.get("count")).intValue();
        int receive = ((Number) book.get("receive_count")).intValue();
        int history = portalCouponDao.countCouponHistoryByCoupon(couponId);
        int drift = receive - history;

        com.dev.mall.portal.service.OpsReconcileService.CouponQuotaOutcome out =
                new com.dev.mall.portal.service.OpsReconcileService.CouponQuotaOutcome();
        out.couponId = couponId;
        out.countBefore = count;
        out.receiveBefore = receive;
        out.historyRows = history;
        out.quotaTotalBefore = count + receive;
        if (drift == 0) {
            // 已一致 ⇒ 不写、0 行（重复调用就落在这里，注册表 idempotency_scope 靠它）
            out.result = "ALREADY_CONSISTENT";
            out.outcomeCode = out.result;
            out.countAfter = count;
            out.receiveAfter = receive;
            out.updatedRows = 0;
            out.quotaTotalAfter = count + receive;
            return out;
        }
        int nextCount = count + drift;
        if (nextCount < 0) {
            // 回收量超过剩余名额 ⇒ 拒（宁可账面不动，也不许出现负剩余 = 凭空多出一个发券口子）
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("QUOTA_RECLAIM_EXCEEDS_REMAINING"),
                    "要回收的名额 " + (-drift) + " 超过剩余 " + count + "，不回写：coupon_id=" + couponId
                            + "（账面 receive_count=" + receive + " 而 history 只有 " + history + " 条，缺口补不平）");
        }
        int rows = portalCouponDao.casReconcileCouponQuota(couponId, count, receive, nextCount, history);
        if (rows == 0) {
            throw new Rejected(409, "CONCURRENT_STATE_CHANGE", List.of("CAS_ZERO_ROW"),
                    "额度账在读取后被改动，本次不回写：coupon_id=" + couponId
                            + "，读到 " + count + "/" + receive);
        }
        out.result = "RECONCILED";
        out.outcomeCode = out.result;
        out.countAfter = nextCount;
        out.receiveAfter = history;
        out.updatedRows = rows;
        out.quotaTotalAfter = nextCount + history;
        LOGGER.warn("MallOps 券额度守恒回写 coupon_id:{} count {} -> {} receive {} -> {} history:{} 总额 {} -> {}",
                couponId, count, nextCount, receive, history, history, out.quotaTotalBefore, out.quotaTotalAfter);
        return out;
    }

    // ------------------------------------------------------------------ 授权 / 回执 / 复查

    /**
     * MO-D104-3b：逐单库存偏差<b>复算</b>（只读）。
     *
     * <p>三件承重的事，按顺序：① 入参形状 ⇒ 缺/非法 409、订单不存在 404（⛔ 零行不许读成「一致」）；
     * ② 逐 sku 合并本单的商品行 ⇒ 「这单该占多少」是<b>归因到单</b>的那一列，而 Σ在途 只是总数；
     * ③ 与该 sku 的账面现值相减 ⇒ 偏差。
     *
     * <p>🔴 <b>Σ在途 用的是 D104-1 那枚写口的同一条 SQL</b>（{@code selectSkuInflightQuantity}）：
     * 两处一旦分叉，「只读复算报出的偏差」就和「写口算出的目标值」对不上 —— 修一次账面脏一次（同 D104-1 的口径）。
     *
     * <p>⛔ 本方法一行都不写：注册表 {@code reconcile_order_stock_delta} 的 {@code lock_rule} 要的是带
     * {@code stock>=n AND lock_stock>=n} 双守卫的写口，那半件仍未建 ⇒ 动作照旧 {@code needs_api}/{@code enabled:false}。
     *
     * <p>「不出结论」有三档，一律 {@code lockDelta=null}（⛔ 不是 0 —— 报 0 会被读成「账面已核对过」）：
     * 证据行 98/102（{@code protectedEvidenceRow=true}）、SKU 行已不存在、以及这两者都不影响
     * {@code result} 的判定（证据行绝不能把一单干净的账报成偏差，反过来也不许替真偏差遮掉）。
     */
    @Override
    public com.dev.mall.portal.service.OpsReconcileService.StockDeltaOutcome inspectOrderStockDelta(Long orderId) {
        if (orderId == null) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("ORDER_ID_REQUIRED"), "缺 order_id");
        }
        if (orderId < 1) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("ORDER_ID_INVALID"), "order_id 必须 >= 1：" + orderId);
        }
        List<Map<String, Object>> raw = portalOrderDao.selectOrderStockDeltaRows(orderId);
        if (raw.isEmpty()) {
            throw new Rejected(404, "ORDER_NOT_FOUND", List.of("ORDER_NOT_FOUND"), "订单不存在：" + orderId);
        }
        int orderStatus = intVal(raw.get(0).get("order_status"));
        int deleteStatus = intVal(raw.get(0).get("order_delete_status"));
        // 只有「未付款且未软删」的单才占锁定账 —— 谓词与 selectSkuInflightQuantity 逐字同一套，⛔ 别只排一半
        boolean holdsLock = orderStatus == ORDER_PENDING && deleteStatus == 0;

        Map<Long, Integer> quantityBySku = new LinkedHashMap<>();
        for (Map<String, Object> r : raw) {
            Object sku = r.get("sku_id");
            if (sku == null) {
                continue; // LEFT JOIN 驱动表是订单：有行但 sku 为空 = 这单没有商品行
            }
            int qty = r.get("quantity") == null ? 0 : ((Number) r.get("quantity")).intValue();
            quantityBySku.merge(((Number) sku).longValue(), qty, Integer::sum);
        }

        com.dev.mall.portal.service.OpsReconcileService.StockDeltaOutcome out =
                new com.dev.mall.portal.service.OpsReconcileService.StockDeltaOutcome();
        out.orderId = orderId;
        out.orderStatus = orderStatus;
        out.orderDeleteStatus = deleteStatus;
        out.rows = new ArrayList<>();
        if (quantityBySku.isEmpty()) {
            out.result = "NO_STOCK_ROWS";
            out.outcomeCode = out.result;
            return out;
        }
        boolean deviation = false;
        for (Map.Entry<Long, Integer> e : quantityBySku.entrySet()) {
            long skuId = e.getKey();
            int quantity = e.getValue();
            com.dev.mall.portal.service.OpsReconcileService.StockDeltaRow row =
                    new com.dev.mall.portal.service.OpsReconcileService.StockDeltaRow();
            row.skuId = skuId;
            row.quantity = quantity;
            row.expectedLockContribution = holdsLock ? quantity : 0;
            boolean protectedRow = skuId == 98L || skuId == 102L;
            row.protectedEvidenceRow = protectedRow;
            Integer lockStock = portalOrderDao.selectSkuLockStock(skuId);
            row.lockStock = lockStock;
            if (lockStock == null) {
                row.inflight = null;
                row.lockDelta = null; // SKU 行不在：算不出偏差，⛔ 不许当 0
            } else {
                int inflight = portalOrderDao.selectSkuInflightQuantity(skuId);
                row.inflight = inflight;
                row.lockDelta = protectedRow ? null : inflight - lockStock;
                if (!protectedRow && row.lockDelta != 0) {
                    deviation = true;
                }
            }
            out.rows.add(row);
        }
        out.result = deviation ? "DEVIATION_FOUND" : "CONSISTENT";
        out.outcomeCode = out.result;
        LOGGER.warn("MallOps 逐单库存复算（order_id={}，status={}，delete={}，行数={}，结论={}）⛔ 只读未回写",
                orderId, orderStatus, deleteStatus, out.rows.size(), out.result);
        return out;
    }

    /**
     * MO-M11-6c（工单 11-6 写半，2026-10-19 用户授权）：逐单库存偏差**修复口**的执行体。
     *
     * <p>三步 = 复算归因（同 {@link #inspectOrderStockDelta}，本事务内现读）→ 对偏差行逐行
     * CAS 回写（{@code expectCurrent}=本事务刚读的现值、目标=现算 Σ在途）→ 全单全有或全无。
     * 🔴 现值已等于 Σ在途的行直接跳过（幂等重入落在 {@code ALREADY_CONSISTENT}）；证据行
     * 98/102 恒零写入（服务层清单外 + SQL WHERE 双道）。
     */
    @Override
    public com.dev.mall.portal.service.OpsReconcileService.StockDeltaRepairOutcome repairOrderStockDelta(Long orderId) {
        if (orderId == null) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("ORDER_ID_REQUIRED"), "缺 order_id");
        }
        if (orderId < 1) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("ORDER_ID_INVALID"), "order_id 必须 >= 1：" + orderId);
        }
        com.dev.mall.portal.service.OpsReconcileService.StockDeltaOutcome ins = inspectOrderStockDelta(orderId);
        if ("NO_STOCK_ROWS".equals(ins.result)) {
            // 订单存在但没有商品行：对锁定账的贡献恒为 0，没有可修的东西（⛔ 不是 404 —— 订单在）
            com.dev.mall.portal.service.OpsReconcileService.StockDeltaRepairOutcome out =
                    new com.dev.mall.portal.service.OpsReconcileService.StockDeltaRepairOutcome();
            out.orderId = ins.orderId;
            out.orderStatus = ins.orderStatus;
            out.orderDeleteStatus = ins.orderDeleteStatus;
            out.rows = new ArrayList<>();
            out.result = "NO_STOCK_ROWS";
            out.outcomeCode = out.result;
            return out;
        }
        return transactionTemplate.execute(status -> doRepairOrderStockDelta(orderId, ins));
    }

    private com.dev.mall.portal.service.OpsReconcileService.StockDeltaRepairOutcome doRepairOrderStockDelta(
            Long orderId, com.dev.mall.portal.service.OpsReconcileService.StockDeltaOutcome ins) {
        com.dev.mall.portal.service.OpsReconcileService.StockDeltaRepairOutcome out =
                new com.dev.mall.portal.service.OpsReconcileService.StockDeltaRepairOutcome();
        out.orderId = ins.orderId;
        out.orderStatus = ins.orderStatus;
        out.orderDeleteStatus = ins.orderDeleteStatus;
        out.rows = new ArrayList<>();
        int totalRows = 0;
        for (com.dev.mall.portal.service.OpsReconcileService.StockDeltaRow r : ins.rows) {
            com.dev.mall.portal.service.OpsReconcileService.StockDeltaRepairRow row =
                    new com.dev.mall.portal.service.OpsReconcileService.StockDeltaRepairRow();
            row.skuId = r.skuId;
            row.protectedEvidenceRow = r.protectedEvidenceRow;
            if (r.protectedEvidenceRow) {
                // 证据行：无结论列（lockDelta=null）⇒ 不进修复、零写入（SQL WHERE 还有第二道）
                row.lockStockBefore = r.lockStock;
                row.target = r.inflight;
                row.updatedRows = 0;
                out.rows.add(row);
                continue;
            }
            // 事务内现读现写：inspect 的读数只用于「哪行有偏差」的归因，CAS 现值必须是本事务的一手读数
            Integer current = portalOrderDao.selectSkuLockStock(r.skuId);
            if (current == null) {
                // inspect 之后 sku 行没了：整单放弃（全有或全无），⛔ 拿半截现场交账
                throw new Rejected(409, "CONCURRENT_STATE_CHANGE", List.of("SKU_ROW_GONE"),
                        "修复事务内 sku 行消失：order_id=" + orderId + "，sku_id=" + r.skuId);
            }
            int inflight = portalOrderDao.selectSkuInflightQuantity(r.skuId);
            row.lockStockBefore = current;
            row.target = inflight;
            int rows = 0;
            if (current != inflight) {
                rows = portalOrderDao.casReconcileSkuLockStock(r.skuId, inflight, current);
                if (rows == 0) {
                    throw new Rejected(409, "CONCURRENT_STATE_CHANGE", List.of("CAS_ZERO_ROW"),
                            "锁定账在事务内被改动，本单整单不回写：order_id=" + orderId
                                    + "，sku_id=" + r.skuId + "，读到 " + current);
                }
            }
            row.updatedRows = rows;
            totalRows += rows;
            out.rows.add(row);
        }
        out.updatedRows = totalRows;
        out.result = totalRows > 0 ? "RECONCILED" : "ALREADY_CONSISTENT";
        out.outcomeCode = out.result;
        LOGGER.warn("MallOps 逐单库存修复（order_id={}，{} 行回写，status={}）",
                orderId, totalRows, out.orderStatus);
        return out;
    }

    /**
     * 🔴 B-4 `reconcile_refund_status` 的执行件（MO-WRAP-W4，方案甲）：以**通道查询为权威读数**，
     * CAS 回填 `oms_order_return_apply.refund_status`。
     *
     * <p>三支回答（{@link com.dev.mall.portal.service.refund.RefundChannel#queryRefunded}）：
     * {@code TRUE} ⇒ 0→1（成功，条件写；幂等重放 0 行 ⇒ ALREADY_CONSISTENT）；
     * {@code FALSE} ⇒ 0→2（通道明确说没退成 —— 把"未知"收敛成"明确失败"，比永远 unknown 好）；
     * {@code null} ⇒ 保持 0 原状不动（**unknown 也是合法终态**，⛔ 不猜 —— 注册表 recovery_policy 逐字）。
     *
     * <p>⛔ 本口**只回填退款状态**：券回退 / 积分冲销是 {@code execute_approved_refund}（L2，通道未验）
     * 的执行链语义，⛔ 塞进来"顺手做"（08 D-2 的教训：业务缺口不许 ops 补）。
     *
     * <p>🔴 通道未验：dev/IT 走 {@code mall.refund.channel=local} 本地桩（读数一律标「通道未验」），
     * 真通道（alipay）在凭据配齐前 {@code ensureUsable} 直接抛 ⇒ 本口整链可达路径只有桩与单测。
     */
    @Override
    public com.dev.mall.portal.service.OpsReconcileService.RefundStatusOutcome reconcileRefundStatus(Long applyId) {
        if (applyId == null || applyId < 1) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("APPLY_ID_REQUIRED"), "缺 apply_id 或非法：" + applyId);
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT refund_status, refund_trade_no, order_id FROM oms_order_return_apply WHERE id = ?", applyId);
        if (rows.isEmpty()) {
            throw new Rejected(404, "REFUND_APPLY_NOT_FOUND", List.of("REFUND_APPLY_NOT_FOUND"),
                    "申请单不存在：" + applyId);
        }
        Map<String, Object> a = rows.get(0);
        Integer statusBefore = a.get("refund_status") == null ? null : intVal(a.get("refund_status"));
        String tradeNo = (String) a.get("refund_trade_no");
        Long orderId = a.get("order_id") == null ? null : ((Number) a.get("order_id")).longValue();
        if (tradeNo == null || tradeNo.isBlank()) {
            throw new Rejected(409, "REFUND_TRADE_NO_MISSING", List.of("REFUND_TRADE_NO_MISSING"),
                    "申请单还没绑幂等号（从未发过通道），无号可查：apply_id=" + applyId);
        }

        com.dev.mall.portal.service.OpsReconcileService.RefundStatusOutcome out =
                new com.dev.mall.portal.service.OpsReconcileService.RefundStatusOutcome();
        out.applyId = applyId;
        out.refundStatusBefore = statusBefore;

        if (statusBefore != null && statusBefore == 1) {
            out.result = "ALREADY_CONSISTENT";
            out.outcomeCode = out.result;
            out.refundStatusAfter = 1;
            out.updatedRows = 0;
            return out;
        }
        if (statusBefore == null || statusBefore != 0) {
            throw new Rejected(409, "REFUND_NOT_PENDING", List.of("REFUND_NOT_PENDING"),
                    "申请单 refund_status 不在「已发起未知(0)」（实际=" + statusBefore + "），对账只查这一态");
        }

        // 订单号取来构造通道查询上下文（查询按幂等号，订单号只是随行字段）
        String orderSn = jdbc.queryForObject(
                "SELECT order_sn FROM oms_order WHERE id = ?", String.class, orderId);
        java.math.BigDecimal refundAmount = jdbc.queryForObject(
                "SELECT IFNULL(return_amount, 0) FROM oms_order_return_apply WHERE id = ?",
                java.math.BigDecimal.class, applyId);
        RefundContext ctx = new RefundContext();
        ctx.setApplyId(applyId);
        ctx.setOrderId(orderId);
        ctx.setOrderSn(orderSn);
        ctx.setRefundTradeNo(tradeNo);
        ctx.setRefundAmount(refundAmount);

        Boolean answer = refundChannel.queryRefunded(ctx);
        out.channel = refundChannel.name();
        out.channelAnswer = String.valueOf(answer);

        int updated;
        if (Boolean.TRUE.equals(answer)) {
            updated = jdbc.update("UPDATE oms_order_return_apply SET refund_status = 1"
                    + " WHERE id = ? AND (refund_status IS NULL OR refund_status = 0)", applyId);
            out.refundStatusAfter = 1;
            out.result = updated == 1 ? "RECONCILED" : "ALREADY_CONSISTENT";
        } else if (Boolean.FALSE.equals(answer)) {
            updated = jdbc.update("UPDATE oms_order_return_apply SET refund_status = 2"
                    + " WHERE id = ? AND (refund_status IS NULL OR refund_status = 0)", applyId);
            out.refundStatusAfter = 2;
            out.result = updated == 1 ? "REFUND_FAILED_CONFIRMED" : "ALREADY_CONSISTENT";
        } else {
            updated = 0;
            out.refundStatusAfter = 0;
            out.result = "UNKNOWN";
        }
        out.updatedRows = updated;
        out.outcomeCode = out.result;
        LOGGER.warn("MallOps 退款结果对账（apply_id={}，channel={}，answer={}，{} → {}，updated={}）【通道未验】",
                applyId, out.channel, out.channelAnswer, statusBefore, out.refundStatusAfter, updated);
        return out;
    }

    /**
     * MO-A4（卡 A-4 执行件）：收货状态修复。
     *
     * <p>与会员侧 {@code confirmReceiveOrder}（11-3）同一把 CAS 谓词，差别只有三件：① 身份 =
     * `/internal/**` 内部门（不取会员上下文，⛔ 无「不能确认他人订单」判定——受控执行面本就无会员主体）；
     * ② 幂等口径 = 「已是收货完成态」零写入（重入落 {@code ALREADY_CONSISTENT}）；③ 状态机其余档
     * （0/1/4/5…）不猜 ⇒ 409 {@code ORDER_NOT_RECEIVABLE}。
     */
    @Override
    public com.dev.mall.portal.service.OpsReconcileService.ReceiveStatusOutcome repairReceiveStatus(Long orderId) {
        if (orderId == null) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("ORDER_ID_REQUIRED"), "缺 order_id");
        }
        if (orderId < 1) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("ORDER_ID_INVALID"), "order_id 必须 >= 1：" + orderId);
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status, confirm_status, receive_time, IFNULL(delete_status, 0) AS delete_status"
                        + " FROM oms_order WHERE id = ?", orderId);
        if (rows.isEmpty()) {
            throw new Rejected(404, "ORDER_NOT_FOUND", List.of("ORDER_NOT_FOUND"), "订单不存在：" + orderId);
        }
        Map<String, Object> o = rows.get(0);
        int status = intVal(o.get("status"));
        int confirmStatus = intVal(o.get("confirm_status"));
        Object receiveTime = o.get("receive_time");
        if (intVal(o.get("delete_status")) == 1) {
            throw new Rejected(409, "SOFT_DELETED", List.of("SOFT_DELETED"), "订单已软删：" + orderId);
        }
        com.dev.mall.portal.service.OpsReconcileService.ReceiveStatusOutcome out =
                new com.dev.mall.portal.service.OpsReconcileService.ReceiveStatusOutcome();
        out.orderId = orderId;
        out.statusBefore = status;
        out.receiveTime = receiveTime == null ? null : String.valueOf(receiveTime);
        if (status == 3 && confirmStatus == 1 && receiveTime != null) {
            out.result = "ALREADY_CONSISTENT";
            out.outcomeCode = out.result;
            out.updatedRows = 0;
            return out;
        }
        if (status != 2) {
            throw new Rejected(409, "ORDER_NOT_RECEIVABLE", List.of("ORDER_NOT_RECEIVABLE"),
                    "订单非「已发货」（status=" + status + "），收货修复只认 status=2");
        }
        int updated = portalOrderDao.casRepairReceiveStatus(orderId);
        if (updated == 0) {
            throw new Rejected(409, "CONCURRENT_STATE_CHANGE", List.of("CAS_ZERO_ROW"),
                    "收货 CAS 零行（并发已抢或状态已变）：order_id=" + orderId);
        }
        out.updatedRows = updated;
        out.result = "RECONCILED";
        out.outcomeCode = out.result;
        out.receiveTime = String.valueOf(jdbc.queryForMap(
                "SELECT receive_time FROM oms_order WHERE id = ?", orderId).get("receive_time"));
        LOGGER.warn("MallOps 收货状态修复（order_id={}，2→3，receive_time={}）", orderId, out.receiveTime);
        return out;
    }

    private Map<String, Object> callLockExecutionAuth(Request request) {
        return jdbc.execute((ConnectionCallback<Map<String, Object>>) con -> {
            // 🔴 过程名**不带 schema 前缀**：JDBC 的 `{call}` 转义在"库名非 mall"的环境（如 IT 夹具库）下，
            //    带前缀写法会解析失败（实测 BadSqlGrammar）；同库调用不需要前缀
            try (CallableStatement cs = con.prepareCall("{call ops_lock_execution_auth(?,?,?,?,?)}")) {
                cs.setObject(1, request.executionId);
                cs.setObject(2, request.planId);
                cs.setObject(3, request.planVersion);
                cs.setObject(4, request.orderId);
                cs.setObject(5, request.expectFence);
                if (!cs.execute()) {
                    return null;
                }
                try (ResultSet rs = cs.getResultSet()) {
                    if (!rs.next()) {
                        return null;
                    }
                    ResultSetMetaData md = rs.getMetaData();
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                        row.put(md.getColumnLabel(i), rs.getObject(i));
                    }
                    return row;
                }
            }
        });
    }

    private Map<String, Object> findReceipt(String idemKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, request_digest, order_id, order_status_after, payment_time"
                        + " FROM ops_reconcile_receipt WHERE idempotency_key = ?", idemKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> lockOrder(long orderId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, status, delete_status, total_amount, payment_time FROM oms_order WHERE id = ? FOR UPDATE",
                orderId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 进行中退款：`oms_order_return_apply.refund_status ∈ {0(已发起),1(成功?)}` —— 本仓口径：
     * `NULL`/`≠0,1` 视为「无进行中退款」；`0` = 已占幂等号尚未回写结果、`1` = 通道已成功
     * ⇒ 两者都**不许**在这张单上做支付修复。
     */
    private boolean hasRefundInProgress(long orderId) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM oms_order_return_apply WHERE order_id = ? AND refund_status IN (0, 1)"
                        + " AND (refund_trade_no IS NOT NULL OR refund_status = 1)", Integer.class, orderId);
        return n != null && n > 0;
    }

    private void rejectRefundInProgress(long orderId, String idemKey) {
        String eventKey = "reconcile_refund_guard:" + idemKey;
        // 🔴 审计必须**活过本次回滚**（04 §B2：「⛔ 拒绝≠丢审计」）⇒ 走**独立事务**（REQUIRES_NEW）。
        //    实测教训：第一版把它写在主事务里，主事务因 Rejected 回滚时审计一起没了（判据当场抓到）。
        auditTxTemplate.execute(status -> jdbc.update(
                "INSERT INTO ops_audit_event (actor, action, detail, event_key)"
                        + " VALUES ('ops-reconcile', 'REFUND_IN_PROGRESS', ?, ?)",
                "{\"order_id\":" + orderId + ",\"idempotency_key\":\"" + idemKey + "\"}", eventKey));
        LOGGER.warn("[M6] 修复期间检出进行中退款，拒绝执行 orderId:{} idemKey:{}", orderId, idemKey);
        throw new Rejected(409, "PRECONDITION_FAILED", List.of("REFUND_IN_PROGRESS"),
                "该订单有进行中的退款，拒绝执行支付修复");
    }

    private void insertReceipt(String idemKey, String requestDigest, long orderId, String amount) {
        jdbc.update("INSERT INTO ops_reconcile_receipt (idempotency_key, request_digest, order_id, action,"
                        + " order_status_after, payment_time)"
                        + " VALUES (?, ?, ?, 'reconcile_order_payment', ?, NOW())",
                idemKey, requestDigest, orderId, ORDER_PAID);
        LOGGER.info("[M6] 修复成功 orderId:{} idemKey:{} amount:{}", orderId, idemKey, amount);
    }

    // ------------------------------------------------------------------ 结果与分类

    private Outcome reconciled(long orderId) {
        Map<String, Object> o = jdbc.queryForMap("SELECT status, payment_time FROM oms_order WHERE id = ?", orderId);
        Outcome out = new Outcome();
        out.result = "RECONCILED";
        out.orderStatus = intVal(o.get("status"));
        out.paymentTime = o.get("payment_time") == null ? null : String.valueOf(o.get("payment_time"));
        out.stockDeducted = Boolean.TRUE;
        return out;
    }

    private Outcome skip(long orderId, Map<String, Object> receipt) {
        Outcome out = new Outcome();
        out.result = "IDEMPOTENT_SKIP";
        out.orderStatus = intVal(receipt.get("order_status_after"));
        out.paymentTime = receipt.get("payment_time") == null ? null : String.valueOf(receipt.get("payment_time"));
        out.stockDeducted = Boolean.FALSE;
        return out;
    }

    /** 04 §B2 零行分类表（**事务外**执行：本次事务已回滚，读到的是他方的权威落库状态）。 */
    private Outcome classifyZeroRow(long orderId, String idemKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status, delete_status, payment_time FROM oms_order WHERE id = ?", orderId);
        if (rows.isEmpty()) {
            throw new Rejected(404, "ORDER_NOT_FOUND", List.of("ORDER_NOT_FOUND"), "订单不存在：" + orderId);
        }
        Map<String, Object> o = rows.get(0);
        int status = intVal(o.get("status"));
        if (intVal(o.get("delete_status")) == 1) {
            throw new Rejected(409, "SOFT_DELETED", List.of("SOFT_DELETED"), "订单已软删");
        }
        if (status == ORDER_PAID && o.get("payment_time") != null) {
            Outcome out = new Outcome();
            out.result = "ALREADY_PAID_OTHER";
            out.orderStatus = status;
            out.paymentTime = String.valueOf(o.get("payment_time"));
            out.stockDeducted = Boolean.FALSE;
            out.outcomeCode = "ALREADY_PAID_OTHER";
            LOGGER.warn("[M6] CAS 零行：业务已恢复但**非本次修复**（不记成功） orderId:{} idemKey:{}", orderId, idemKey);
            return out;
        }
        if (status == ORDER_CLOSED || status == ORDER_INVALID) {
            throw new Rejected(409, "ORDER_CLOSED", List.of("ORDER_CLOSED"), "订单已关闭/已失效：status=" + status);
        }
        throw new Rejected(409, "CONCURRENT_STATE_CHANGE", List.of("CAS_ZERO_ROW"),
                "CAS 零行且状态未收敛：status=" + status);
    }

    // ------------------------------------------------------------------ 小工具

    public static String readAmount(String paramsSnapshotJson) {
        // 🔴 键名口径（MO-M7g 修 7f-C）：冻结快照 = 计划行 `params` 的**原字节**，其关键三键由
        //    `ops_compute_command_digest` 固定为 `order_id/amount/currency` ⇒ 这里读 `amount`；
        //    ⛔ 请求体的 `expect_amount` 只是入口身份线索，执行依据一律取冻结值（04 §B2）。
        String amount = extract(paramsSnapshotJson, "amount");
        if (amount == null || amount.isBlank()) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("EXPECT_AMOUNT_MISSING"),
                    "冻结参数里没有 amount");
        }
        return amount;
    }

    public static Integer readPayType(String paramsSnapshotJson) {
        String v = extract(paramsSnapshotJson, "pay_type");
        try {
            return v == null ? null : Integer.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 极简 JSON 取值（冻结参数是扁平的固定字段序对象；⛔ 不引第三方 JSON 依赖，避免与既有栈混用）。 */
    public static String extract(String json, String key) {
        if (json == null) {
            return null;
        }
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) {
            return null;
        }
        int colon = json.indexOf(':', i + needle.length());
        if (colon < 0) {
            return null;
        }
        int start = colon + 1;
        while (start < json.length() && Character.isWhitespace(json.charAt(start))) {
            start++;
        }
        if (start >= json.length()) {
            return null;
        }
        char q = json.charAt(start);
        if (q == '"') {
            int end = json.indexOf('"', start + 1);
            return end < 0 ? null : json.substring(start + 1, end);
        }
        int end = start;
        while (end < json.length() && ",}\n".indexOf(json.charAt(end)) < 0) {
            end++;
        }
        return json.substring(start, end).trim();
    }

    /** 规范化请求摘要：固定字段序 + 金额十进制字符串（⛔ 不依赖语言默认 JSON 序列化）。 */
    public static String digest(long orderId, String amount, Long planId, Long executionId) {
        String canonical = "order_id=" + orderId + "|expect_amount=" + amount + "|plan_id=" + planId
                + "|execution_id=" + executionId;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] out = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : out) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("摘要算法不可用", e);
        }
    }

    public static boolean truthy(Object v) {
        if (v == null) {
            return false;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue() == 1;
        }
        return "1".equals(String.valueOf(v).trim()) || "true".equalsIgnoreCase(String.valueOf(v).trim());
    }

    public static int intVal(Object v) {
        return v == null ? -1 : Integer.parseInt(String.valueOf(v).trim());
    }

    public static long longVal(Object v) {
        return v == null ? -1L : Long.parseLong(String.valueOf(v).trim());
    }

    /** 供日志/诊断用：不发任何写（本类唯一的读-only 出口）。 */
    static List<String> codesOf(Rejected r) {
        return new ArrayList<>(r.failed);
    }
}
