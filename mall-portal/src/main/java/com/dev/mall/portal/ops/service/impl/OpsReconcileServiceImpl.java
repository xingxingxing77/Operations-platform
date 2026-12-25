package com.dev.mall.portal.ops.service.impl;

import com.dev.mall.portal.aftersale.dto.RefundContext;
import com.dev.mall.portal.ops.service.OpsReconcileService;
import com.dev.mall.portal.order.service.OmsPortalOrderService;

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
 * 受控修复执行在 portal 侧的实现：把一次已授权的修复动作应用到订单、优惠券或库存账上。
 *
 * <p>支付修复按固定顺序执行：先用存储过程 ops_lock_execution_auth 锁住修复执行记录并取回授权时确定并保存的命令字段，
 * 再核对幂等回执（同一幂等键且请求摘要一致则直接返回幂等结果，摘要不一致返回 409），做一次只读的退款进度复查，
 * 按主键锁定订单行，用锁后读到的权威值校验订单存在、未软删且金额与授权时确定的金额一致，再次复查退款，
 * 然后复用既有的 paySuccess 链路更新支付状态并释放锁定库存，最后写入成功回执并提交。
 * CAS 更新 0 行时抛出零行信号让整个事务回滚，再由事务外重新读取订单状态做分类；必须在事务外读，
 * 因为回滚之后才能看到其他事务已提交的结果。
 *
 * <p>退款并发处理：退款创建路径不锁 oms_order 行（AlipayRefundServiceImpl 没有事务注解，只做条件 UPDATE），
 * 因此无法用订单行锁保证「没有进行中的退款」。这里改为在锁订单前后各做一次只读复查，发现 refund_status
 * 为 0 或 1 的申请就返回 409 并写审计。两次复查之间仍有一个很窄的窗口，不是严格互斥，好处是不必改动既有退款链路。
 *
 * <p>本类不新增任何写 oms_order 的路径：状态变更与库存处理全部交给既有的 paySuccess（内部由
 * PaymentIdempotentGuard#markPaidById 做 CAS），本类只负责调用前校验、成功后回执和零行分类。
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

    /** 券归还端点唯一受理的动作名；执行记录里保存的 action 必须与它一致，网关也按同名动作分派。 */
    static final String ACTION_RETURN_COUPON_BY_ORDER = "return_coupon_by_order";

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private OmsPortalOrderService portalOrderService;
    /** 券归还动作的写入口：PortalCouponDao#returnUsedCouponByOrder，条件更新，重复执行不会多退。 */
    @Autowired
    private com.dev.mall.portal.marketing.dao.PortalCouponDao portalCouponDao;
    /** 库存锁定账修复用到的三条 SQL：读取当前 lock_stock、重算在途占用总量、按旧值 CAS 回写。 */
    @Autowired
    private com.dev.mall.portal.order.dao.PortalOrderDao portalOrderDao;
    /** 退款结果查询通道，由配置 mall.refund.channel 选择：local 为本地桩，alipay 为真实通道，两者互斥。 */
    @Autowired
    private com.dev.mall.portal.aftersale.channel.RefundChannel refundChannel;
    @Autowired
    private TransactionTemplate transactionTemplate;
    /** 审计专用事务（REQUIRES_NEW）：拒绝路径必须让审计记录独立提交，不能随主事务一起回滚。 */
    private TransactionTemplate auditTxTemplate;

    @jakarta.annotation.PostConstruct
    void initAuditTx() {
        auditTxTemplate = new TransactionTemplate(transactionManager);
        auditTxTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    /** 业务拒绝：携带 HTTP 状态码、错误码和失败项列表，由 Controller 转成响应体。 */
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

    /** CAS 更新 0 行时抛出的内部信号：抛出即回滚本次事务（连同可能已做的库存动作），由外层在事务外重新读取状态并分类。 */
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
            // 事务已回滚，只能在事务外重新读取订单状态再做分类
            return classifyZeroRow(z.orderId, z.idemKey);
        }
    }

    private Outcome doReconcile(Request request, String idempotencyKey) {
        // 第一步：调用存储过程 ops_lock_execution_auth 锁住 ops_repair_execution 的这条执行记录，取回授权时确定并保存的命令字段
        Map<String, Object> auth = callLockExecutionAuth(request);
        if (auth == null || !truthy(auth.get("auth_ok"))) {
            String reason = auth == null ? "NO_SUCH_EXECUTION" : String.valueOf(auth.get("reason"));
            throw new Rejected(409, "EXECUTION_NOT_AUTHORIZED", List.of(reason),
                    "执行授权未通过：" + reason);
        }
        // 执行依据只取授权时确定并保存的值，请求体里的同名字段不能覆盖
        long orderId = longVal(auth.get("frozen_order_id"));
        String idemKey = String.valueOf(auth.get("idempotency_key"));
        String paramsSnapshot = String.valueOf(auth.get("params_snapshot"));
        String frozenAmount = readAmount(paramsSnapshot);
        Integer payType = readPayType(paramsSnapshot);
        String requestDigest = digest(orderId, frozenAmount, request.planId, request.executionId);

        // 幂等快速路径：已有回执且请求摘要一致时直接返回
        Map<String, Object> receipt = findReceipt(idemKey);
        if (receipt != null) {
            if (requestDigest.equals(String.valueOf(receipt.get("request_digest")))) {
                return skip(orderId, receipt);
            }
            throw new Rejected(409, "IDEMPOTENCY_KEY_CONFLICT", List.of("REQUEST_DIGEST_MISMATCH"),
                    "同幂等键的内容与首次提交不一致");
        }

        // 退款复查之一：锁订单行之前
        if (hasRefundInProgress(orderId)) {
            rejectRefundInProgress(orderId, idemKey);
        }

        // 锁定订单行，后续校验一律使用锁后读到的值
        Map<String, Object> order = lockOrder(orderId);
        if (order == null) {
            throw new Rejected(404, "ORDER_NOT_FOUND", List.of("ORDER_NOT_FOUND"), "订单不存在：" + orderId);
        }
        if (intVal(order.get("delete_status")) == 1) {
            throw new Rejected(409, "SOFT_DELETED", List.of("SOFT_DELETED"), "订单已软删");
        }

        // 只校验能原子判定的两项：软删与金额。这里刻意不预判 status：
        // 已付款、已关闭、已失效要等 CAS 更新 0 行之后再分类，
        // 否则别的请求刚完成支付时会被误报成状态冲突。
        int status = intVal(order.get("status"));
        BigDecimal orderAmount = new BigDecimal(String.valueOf(order.get("total_amount")));
        if (orderAmount.compareTo(new BigDecimal(frozenAmount)) != 0) {
            // 金额一律用 BigDecimal#compareTo 比较，避免浮点误差
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("AMOUNT_MISMATCH"),
                    "订单金额 " + orderAmount.toPlainString() + " ≠ 冻结期望 " + frozenAmount);
        }

        // 退款复查之二：锁定之后再次确认，期间出现退款就拒绝并写审计
        if (hasRefundInProgress(orderId)) {
            rejectRefundInProgress(orderId, idemKey);
        }

        // 复用既有支付成功链路更新状态并释放锁定库存，其内部由 markPaidById 做 CAS；
        // 入账来源标记为 ops-repair，便于事后查到这个修复动作留下的记录
        Integer rows = portalOrderService.paySuccess(orderId, payType == null ? 2 : payType,
                com.dev.mall.portal.ops.component.TradeEventRecorder.SOURCE_OPS_REPAIR);
        if (rows == null || rows == 0) {
            throw new ZeroRow(orderId, idemKey);
        }

        // 只有成功路径才写回执
        insertReceipt(idemKey, requestDigest, orderId, frozenAmount);
        return reconciled(orderId);
    }

    // ------------------------------------------------------------------ 券归还

    @Override
    public CouponOutcome returnCoupon(Request request, String idempotencyKey) {
        if (request == null || request.executionId == null) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("EXECUTION_ID_REQUIRED"), "缺 execution_id");
        }
        return transactionTemplate.execute(status -> doReturnCoupon(request));
    }

    /**
     * 与支付修复共用同一套授权锁，并额外核对执行记录里保存的 action 必须是券归还：
     * 防止拿着 B 动作的授权调用 A 动作的端点。网关按动作分派之外，服务端再核对一次。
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
        // 条件更新只按 order_id 与 use_status=1 匹配，不按 member_id/coupon_id 取首行；0 行表示没有券或已经退过
        int rows = portalCouponDao.returnUsedCouponByOrder(orderId);
        CouponOutcome out = new CouponOutcome();
        out.returnedRows = rows;
        out.result = rows > 0 ? "RECONCILED" : "NOTHING_TO_RETURN";
        out.outcomeCode = out.result;
        LOGGER.warn("MallOps 券归还（order_id={}，改动 {} 行，execution_id={}）", orderId, rows, request.executionId);
        return out;
    }

    /**
     * 把某个 SKU 的锁定库存数量修正为当前在途占用总量。
     *
     * <p>读现值、重算在途总量、按旧值 CAS 回写三步在同一个事务内完成。目标值不能放到事务外计算：
     * 期间若有并发下单，读到的旧值就不再是回写时的现值，会把别人刚锁走的数量覆盖掉。
     * CAS 的期望值就是本事务刚读到的值，账面被其他请求改动过时更新 0 行，直接返回 409，不拿旧值冒充成功。
     *
     * <p>现值已经等于在途总量时不做任何写入，返回 ALREADY_CONSISTENT；重复调用因此是幂等的。
     * 只有真实偏差才需要人工升级处理，已一致不算异常。
     */
    @Override
    public StockLockOutcome reconcileStockLockLedger(Long skuId) {
        if (skuId == null) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("SKU_ID_REQUIRED"), "缺 sku_id");
        }
        if (skuId < 1) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("SKU_ID_INVALID"), "sku_id 必须 >= 1：" + skuId);
        }
        // SKU 98 的 -24 与 102 的 -8 是修复功能上线前无守卫 SQL 留下的现场证据，必须保持原样。
        // 这里先挡一次是为了给调用方明确的错误码；CAS 语句的 WHERE 里还有同一条排除，防止其他调用路径绕过。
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
            // 更新 0 行说明读取之后账面又被改动；也可能命中了受保护行，这里作为第二道拦截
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
     * 按领取记录修正券模板的剩余名额与已领取数，保持两者之和不变。
     *
     * <p>唯一可信的来源是 sms_coupon_history 的实际行数；用账面 receive_count 去反推账面，偏差恒为 0。
     * 修正时两列在同一条 UPDATE 里按相反方向改动，count + receive_count 保持不变，前后总额相等即额度守恒。
     *
     * <p>整个方法只有一条 UPDATE，MySQL 单语句原子，不会出现改了一半的中间状态；
     * 读取与写入之间的并发改动由 CAS 同时比对两列现值来拦截，不为此再增加第二个写入点。
     */
    @Override
    public com.dev.mall.portal.ops.service.OpsReconcileService.CouponQuotaOutcome reconcileCouponQuota(Long couponId) {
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

        com.dev.mall.portal.ops.service.OpsReconcileService.CouponQuotaOutcome out =
                new com.dev.mall.portal.ops.service.OpsReconcileService.CouponQuotaOutcome();
        out.couponId = couponId;
        out.countBefore = count;
        out.receiveBefore = receive;
        out.historyRows = history;
        out.quotaTotalBefore = count + receive;
        if (drift == 0) {
            // 已经一致：不写入，重复调用会走到这里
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
            // 回收量超过剩余名额就拒绝：宁可账面不动，也不能让剩余名额变成负数，否则等于凭空多出发券额度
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
     * 只读复算某个订单对库存锁定账的贡献，并与该 SKU 的账面 lock_stock 比较，给出偏差。
     *
     * <p>按顺序做三件事：校验入参（缺失或非法返回 409，订单不存在返回 404，查不到行不能当成一致）；
     * 把本单同一 SKU 的商品行数量合并，得到这单应该占用多少，这是能归因到单的数值，而在途占用总量只是总数；
     * 再与该 SKU 的账面现值相减得到偏差。
     *
     * <p>在途占用总量使用与库存锁定账修复相同的 SQL（selectSkuInflightQuantity）。两处算法一旦不同，
     * 只读复算报出的偏差就会和修复时算出的目标值对不上，修一次账面反而脏一次。
     *
     * <p>本方法不写任何数据。带 stock>=n 与 lock_stock>=n 双守卫的库存修复写入尚未实现，
     * 因此对应动作仍标记为需要补接口（needs_api）且未启用（enabled:false）。
     *
     * <p>受保护的证据行 98/102 和找不到 SKU 行时不下结论：lockDelta 一律为 null 而不是 0，
     * 报 0 会被读成「已核对且一致」。证据行也不参与 result 的判定：既不能把干净的单报成偏差，
     * 也不能替真实偏差遮掩。
     */
    @Override
    public com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaOutcome inspectOrderStockDelta(Long orderId) {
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
        // 只有未付款且未软删的订单才占用锁定库存；判断条件必须与 selectSkuInflightQuantity 完全一致，不能只判一半
        boolean holdsLock = orderStatus == ORDER_PENDING && deleteStatus == 0;

        Map<Long, Integer> quantityBySku = new LinkedHashMap<>();
        for (Map<String, Object> r : raw) {
            Object sku = r.get("sku_id");
            if (sku == null) {
                continue; // 查询以订单为驱动表，有行但 sku 为空表示这单没有商品行
            }
            int qty = r.get("quantity") == null ? 0 : ((Number) r.get("quantity")).intValue();
            quantityBySku.merge(((Number) sku).longValue(), qty, Integer::sum);
        }

        com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaOutcome out =
                new com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaOutcome();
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
            com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaRow row =
                    new com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaRow();
            row.skuId = skuId;
            row.quantity = quantity;
            row.expectedLockContribution = holdsLock ? quantity : 0;
            boolean protectedRow = skuId == 98L || skuId == 102L;
            row.protectedEvidenceRow = protectedRow;
            Integer lockStock = portalOrderDao.selectSkuLockStock(skuId);
            row.lockStock = lockStock;
            if (lockStock == null) {
                row.inflight = null;
                row.lockDelta = null; // SKU 行不存在，算不出偏差，不能记作 0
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
     * 修复某个订单涉及的库存锁定账偏差，整单要么全部写入要么全部不写。
     *
     * <p>先按订单复算各 SKU 的偏差（与只读复算逻辑相同，读数取自本事务），再对每个偏差行做 CAS 回写：
     * 期望值是本事务刚读到的 lock_stock，目标值是当前在途占用总量。现值已一致的行直接跳过，
     * 重复调用会返回 ALREADY_CONSISTENT。受保护的 SKU 98/102 始终不写入：服务层先排除，SQL 的 WHERE 再挡一次。
     */
    @Override
    public com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaRepairOutcome repairOrderStockDelta(Long orderId) {
        if (orderId == null) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("ORDER_ID_REQUIRED"), "缺 order_id");
        }
        if (orderId < 1) {
            throw new Rejected(409, "PRECONDITION_FAILED", List.of("ORDER_ID_INVALID"), "order_id 必须 >= 1：" + orderId);
        }
        com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaOutcome ins = inspectOrderStockDelta(orderId);
        if ("NO_STOCK_ROWS".equals(ins.result)) {
            // 订单存在但没有商品行，对锁定账的贡献恒为 0，没有可修的内容；这不是 404，订单还在
            com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaRepairOutcome out =
                    new com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaRepairOutcome();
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

    private com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaRepairOutcome doRepairOrderStockDelta(
            Long orderId, com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaOutcome ins) {
        com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaRepairOutcome out =
                new com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaRepairOutcome();
        out.orderId = ins.orderId;
        out.orderStatus = ins.orderStatus;
        out.orderDeleteStatus = ins.orderDeleteStatus;
        out.rows = new ArrayList<>();
        int totalRows = 0;
        for (com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaRow r : ins.rows) {
            com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaRepairRow row =
                    new com.dev.mall.portal.ops.service.OpsReconcileService.StockDeltaRepairRow();
            row.skuId = r.skuId;
            row.protectedEvidenceRow = r.protectedEvidenceRow;
            if (r.protectedEvidenceRow) {
                // 受保护的证据行没有结论，跳过修复；SQL 的 WHERE 里还有第二道拦截
                row.lockStockBefore = r.lockStock;
                row.target = r.inflight;
                row.updatedRows = 0;
                out.rows.add(row);
                continue;
            }
            // 在事务内重新读取并立即回写：前面的复算只用来定位哪一行有偏差，CAS 的期望值必须是本事务读到的值
            Integer current = portalOrderDao.selectSkuLockStock(r.skuId);
            if (current == null) {
                // 复算之后 SKU 行消失：整单放弃，不提交只改了一半的结果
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
     * 以退款通道的查询结果为准，回填退款申请单 oms_order_return_apply.refund_status。
     *
     * <p>通道回答分三种：TRUE 表示已退款成功，把 0 改为 1，条件更新，重复执行时更新 0 行即视为已一致；
     * FALSE 表示通道明确说没退成，把 0 改为 2，把「未知」收敛成「明确失败」；
     * null 表示通道也说不清，保持 0 不动。未知也是合法终态，这里不猜测。
     *
     * <p>本接口只回填退款状态：券回退、积分冲销属于退款执行链路的职责，不在这里顺手处理。
     *
     * <p>真实通道尚未验证：开发和测试环境使用 mall.refund.channel=local 的本地桩，只能验证本地桩的行为；
     * 支付宝通道在凭据配齐前会在 ensureUsable 处直接抛异常，因此当前可达路径只有桩和单元测试。
     */
    @Override
    public com.dev.mall.portal.ops.service.OpsReconcileService.RefundStatusOutcome reconcileRefundStatus(Long applyId) {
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

        com.dev.mall.portal.ops.service.OpsReconcileService.RefundStatusOutcome out =
                new com.dev.mall.portal.ops.service.OpsReconcileService.RefundStatusOutcome();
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

        // 取订单号只为补齐通道查询上下文；查询本身按退款幂等号进行，订单号只是随行字段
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
     * 把已发货订单修正为已收货：status 改为 3、confirm_status 改为 1、写入 receive_time。
     *
     * <p>与会员侧 confirmReceiveOrder 使用同一套 CAS 条件，差别有三点：调用身份来自 /internal/** 内部接口，
     * 不受理会员上下文，因此没有「不能确认他人订单」的判定；订单已经处于收货完成态时零写入并返回
     * ALREADY_CONSISTENT；其余状态（0/1/4/5 等）不做推断，一律返回 409 ORDER_NOT_RECEIVABLE。
     */
    @Override
    public com.dev.mall.portal.ops.service.OpsReconcileService.ReceiveStatusOutcome repairReceiveStatus(Long orderId) {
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
        com.dev.mall.portal.ops.service.OpsReconcileService.ReceiveStatusOutcome out =
                new com.dev.mall.portal.ops.service.OpsReconcileService.ReceiveStatusOutcome();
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

    /** 调用授权存储过程并返回被锁住的执行行字段；没有结果集时返回 null。 */
    private Map<String, Object> callLockExecutionAuth(Request request) {
        return jdbc.execute((ConnectionCallback<Map<String, Object>>) con -> {
            // 过程名不带库名前缀：JDBC 的 {call} 转义在库名不是 mall 的环境（例如集成测试库）下
            // 带前缀会解析失败并报 BadSqlGrammar，同库调用本来也不需要前缀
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
     * 判断订单是否存在进行中的退款。
     *
     * <p>refund_status 为 0 表示已占用退款幂等号但结果尚未回写，为 1 表示通道已退款成功；
     * 这两种情况下都禁止对该订单做支付修复。状态 0 还要求已经绑定退款幂等号，从未发起过退款的申请不算。
     * NULL 或其他值视为没有进行中的退款。
     */
    private boolean hasRefundInProgress(long orderId) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM oms_order_return_apply WHERE order_id = ? AND refund_status IN (0, 1)"
                        + " AND (refund_trade_no IS NOT NULL OR refund_status = 1)", Integer.class, orderId);
        return n != null && n > 0;
    }

    private void rejectRefundInProgress(long orderId, String idemKey) {
        String eventKey = "reconcile_refund_guard:" + idemKey;
        // 审计必须活过本次回滚，所以走 REQUIRES_NEW 独立事务。
        // 早期版本把审计写进主事务，主事务因拒绝而回滚时审计也一起丢失，这里不能退回去。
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

    /** CAS 更新 0 行后的分类，必须在事务外执行：本次事务已回滚，读到的才是别的事务已提交的状态。 */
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
        // 授权时保存的参数快照是修复计划行 params 字段的原始内容，固定包含 order_id / amount / currency 三个键，这里取 amount；
        // 请求体里的 expect_amount 只是入口线索，执行金额一律以授权时确定的值为准。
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

    /** 从扁平 JSON 中取一个键的值；授权参数结构固定，因此不引入第三方 JSON 库。 */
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

    /** 生成规范化的请求摘要：按固定字段顺序拼接，金额使用十进制字符串，避免依赖默认 JSON 序列化。 */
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

    /** 供日志和诊断使用：只读，不产生任何写入。 */
    static List<String> codesOf(Rejected r) {
        return new ArrayList<>(r.failed);
    }
}
