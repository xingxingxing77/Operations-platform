package com.dev.mall.portal.ops.controller;

import com.dev.mall.portal.ops.service.OpsReconcileService;
import com.dev.mall.portal.ops.service.impl.OpsReconcileServiceImpl;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MallOps 受控修复执行的 portal 侧入口（内部接口，供服务间调用）；
 * 每个端点对应运维动作注册表中的一个动作，请求/响应形状按契约实现。
 *
 * <pre>
 * POST /internal/ops/reconcile/order-payment
 * Headers: X-Mall-Internal-Token; X-Mall-Idempotency-Key: {plan_id}:{action}:{attempt}
 * body { "order_id":1024, "expect_amount":"99.00", "plan_id":88, "execution_id":45 }
 * → 200 { "result":"RECONCILED", "order_status":1, "payment_time":"…", "stock_deducted":true }
 * → 200 { "result":"IDEMPOTENT_SKIP", "order_status":1 }
 * → 409 { "code":"PRECONDITION_FAILED", "failed":["AMOUNT_MISMATCH"], "detail":{…} }
 * → 409 { "code":"CONCURRENT_STATE_CHANGE", "failed":["ORDER_NOT_PENDING"] }
 * </pre>
 *
 * <p>鉴权依赖既有机制：路径在 {@code /internal/**} 前缀下，由 {@code InternalAuthInterceptor} 统一校验
 * {@code X-Mall-Internal-Token}，本类不自建第二套凭据校验；整类挂在 {@code @ConditionalOnProperty(mall.ops.enabled=true)}
 * 上，开关关闭时路由不注册（表现为 404）。
 *
 * <p>本类不写业务逻辑：请求体反序列化后交给 Service，再把结果或拒绝转成契约要求的响应形状；
 * 所有判定都在 {@code OpsReconcileServiceImpl} 的事务里完成。
 *
 * <p>请求体里的 {@code order_id}/{@code plan_id}/{@code plan_version} 只作入口身份线索，
 * 真正的执行参数以授权时确定的命令字段为准。
 */
@Controller
@Hidden
@Tag(name = "InternalOpsReconcileController", description = "MallOps 受控修复执行（内部接口，服务间调用）")
@RequestMapping("/internal/ops/reconcile")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class InternalOpsReconcileController {

    @Autowired
    private OpsReconcileService opsReconcileService;

    /** 订单支付修复入口，请求/响应契约见类注释。 */
    @Operation(summary = "订单支付修复（受控执行，内部接口）")
    @RequestMapping(value = "/order-payment", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> orderPayment(
            @RequestBody(required = false) OpsReconcileService.Request request,
            @RequestHeader(value = "X-Mall-Idempotency-Key", required = false) String idempotencyKey) {
        try {
            OpsReconcileService.Outcome out = opsReconcileService.reconcile(request, idempotencyKey);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("result", out.result);
            data.put("order_status", out.orderStatus);
            if (out.paymentTime != null) {
                data.put("payment_time", out.paymentTime);
            }
            if (out.stockDeducted != null) {
                data.put("stock_deducted", out.stockDeducted);
            }
            if (out.outcomeCode != null) {
                data.put("outcome_code", out.outcomeCode);
            }
            return ResponseEntity.ok(envelope(200, "OK", data));
        } catch (OpsReconcileServiceImpl.Rejected rejected) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("code", rejected.code);
            data.put("failed", rejected.failed == null ? new ArrayList<String>() : new ArrayList<>(rejected.failed));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("message", rejected.getMessage());
            data.put("detail", detail);
            return ResponseEntity.status(rejected.httpStatus)
                    .body(envelope(rejected.httpStatus, rejected.getMessage(), data));
        }
    }

    /** 按订单归还券，处理流程与 {@link #orderPayment} 相同。 */
    @Operation(summary = "按订单归还券（受控执行，内部接口；L1 动作 return_coupon_by_order）")
    @RequestMapping(value = "/return-coupon", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> returnCoupon(
            @RequestBody(required = false) OpsReconcileService.Request request,
            @RequestHeader(value = "X-Mall-Idempotency-Key", required = false) String idempotencyKey) {
        try {
            OpsReconcileService.CouponOutcome out = opsReconcileService.returnCoupon(request, idempotencyKey);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("result", out.result);
            data.put("returned_rows", out.returnedRows);
            if (out.outcomeCode != null) {
                data.put("outcome_code", out.outcomeCode);
            }
            return ResponseEntity.ok(envelope(200, "OK", data));
        } catch (OpsReconcileServiceImpl.Rejected rejected) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("code", rejected.code);
            data.put("failed", rejected.failed == null ? new ArrayList<String>() : new ArrayList<>(rejected.failed));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("message", rejected.getMessage());
            data.put("detail", detail);
            return ResponseEntity.status(rejected.httpStatus)
                    .body(envelope(rejected.httpStatus, rejected.getMessage(), data));
        }
    }

    /**
     * 库存锁定账修复（受控执行，内部接口；L2 动作 {@code reconcile_stock_lock_ledger}）。
     *
     * <pre>
     * POST /internal/ops/reconcile/stock-lock-ledger
     * Headers: X-Mall-Internal-Token（/internal/** 前缀统一鉴权，本类不自建第二套凭据）
     * body { "sku_id":110 }
     * → 200 {code:200, data:{result:"RECONCILED|ALREADY_CONSISTENT", sku_id, lock_stock_before, inflight, updated_rows, outcome_code}}
     * → 409 {code:"EVIDENCE_ROW_PROTECTED|CONCURRENT_STATE_CHANGE|PRECONDITION_FAILED", …}
     * → 404 {code:"SKU_NOT_FOUND", …}
     * </pre>
     *
     * <p>目标值不由请求体给：体里只有 {@code sku_id}（注册表 {@code params_schema} 声明的唯一入参），
     * 要写成多少由服务层按在途占用重算。运维指定一个数在这个接口上没有入口，写口因此被刻意收紧。
     *
     * <p>与订单粒度动作的差别（同 {@code timeoutCancelSweep} 一族）：本动作目标是 sku 行不是订单，
     * 因此不走订单粒度的 {@code ops_lock_execution_auth} 授权存储过程（该过程入参含 {@code p_order_id}
     * 且逐项核对，批量/非订单粒度目标套不上）。安全约束 = {@code /internal/**} 前缀统一鉴权
     * + 整类 {@code mall.ops.enabled} 开关 + SQL 里的证据行硬拒。
     */
    @Operation(summary = "库存锁定账修复（受控执行，内部接口；L2 动作 reconcile_stock_lock_ledger）")
    @RequestMapping(value = "/stock-lock-ledger", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> stockLockLedger(
            @RequestBody(required = false) Map<String, Object> body) {
        try {
            OpsReconcileService.StockLockOutcome out =
                    opsReconcileService.reconcileStockLockLedger(readSkuId(body));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("result", out.result);
            data.put("sku_id", out.skuId);
            data.put("lock_stock_before", out.lockStockBefore);
            data.put("inflight", out.inflight);
            data.put("updated_rows", out.updatedRows);
            data.put("outcome_code", out.outcomeCode);
            return ResponseEntity.ok(envelope(200, "OK", data));
        } catch (OpsReconcileServiceImpl.Rejected rejected) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("code", rejected.code);
            data.put("failed", rejected.failed == null ? new ArrayList<String>() : new ArrayList<>(rejected.failed));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("message", rejected.getMessage());
            data.put("detail", detail);
            return ResponseEntity.status(rejected.httpStatus)
                    .body(envelope(rejected.httpStatus, rejected.getMessage(), data));
        }
    }

    /**
     * 逐单库存偏差复算（只读，内部接口；L2 动作 {@code reconcile_order_stock_delta} 的复算半）。
     *
     * <pre>
     * GET /internal/ops/reconcile/stock-delta?order_id=1024
     * Headers: X-Mall-Internal-Token
     * → 200 {code:200, data:{result:"CONSISTENT|DEVIATION_FOUND|NO_STOCK_ROWS", order_id, order_status,
     *                        order_delete_status, rows:[{sku_id, quantity, expected_lock_contribution,
     *                        inflight, lock_stock, lock_delta, protected_evidence_row}], outcome_code}}
     * → 409 {code:"PRECONDITION_FAILED", failed:["ORDER_ID_REQUIRED|ORDER_ID_INVALID"]}
     * → 404 {code:"ORDER_NOT_FOUND"}
     * </pre>
     *
     * <p><b>这是读接口，不是写接口</b>：注册表对该动作 {@code lock_rule} 的要求是带
     * {@code stock>=n AND lock_stock>=n} 守卫的写接口，那半个动作尚未实现，因此动作在注册表中
     * 保持 {@code status: needs_api} / {@code enabled: false}，本接口可用不改变这一状态。
     * 它存在的意义是让「某类锁定偏差由哪个订单带入」可复现地排查。
     */
    @Operation(summary = "逐单库存偏差复算（只读，内部接口；L2 动作 reconcile_order_stock_delta 的复算半）")
    @RequestMapping(value = "/stock-delta", method = RequestMethod.GET)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> stockDelta(
            @org.springframework.web.bind.annotation.RequestParam(value = "order_id", required = false) Long orderId) {
        try {
            OpsReconcileService.StockDeltaOutcome out = opsReconcileService.inspectOrderStockDelta(orderId);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("result", out.result);
            data.put("order_id", out.orderId);
            data.put("order_status", out.orderStatus);
            data.put("order_delete_status", out.orderDeleteStatus);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (OpsReconcileService.StockDeltaRow r : out.rows) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("sku_id", r.skuId);
                row.put("quantity", r.quantity);
                row.put("expected_lock_contribution", r.expectedLockContribution);
                row.put("inflight", r.inflight);
                row.put("lock_stock", r.lockStock);
                row.put("lock_delta", r.lockDelta);
                row.put("protected_evidence_row", r.protectedEvidenceRow);
                rows.add(row);
            }
            data.put("rows", rows);
            data.put("outcome_code", out.outcomeCode);
            return ResponseEntity.ok(envelope(200, "OK", data));
        } catch (OpsReconcileServiceImpl.Rejected rejected) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("code", rejected.code);
            data.put("failed", rejected.failed == null ? new ArrayList<String>() : new ArrayList<>(rejected.failed));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("message", rejected.getMessage());
            data.put("detail", detail);
            return ResponseEntity.status(rejected.httpStatus)
                    .body(envelope(rejected.httpStatus, rejected.getMessage(), data));
        }
    }

    /**
     * 逐单库存偏差修复（受控执行，内部接口；L2 动作 {@code reconcile_order_stock_delta} 的写半）。
     *
     * <pre>
     * POST /internal/ops/reconcile/order-stock-delta
     * Headers: X-Mall-Internal-Token（/internal/** 前缀统一鉴权，本类不自建第二套凭据）
     * body { "order_id":1024 }
     * → 200 {code:200, data:{result:"RECONCILED|ALREADY_CONSISTENT|NO_STOCK_ROWS", order_id, order_status,
     *                        order_delete_status, updated_rows, rows:[{sku_id, lock_stock_before, target,
     *                        updated_rows, protected_evidence_row}], outcome_code}}
     * → 409 {code:"PRECONDITION_FAILED|CONCURRENT_STATE_CHANGE", …}
     * → 404 {code:"ORDER_NOT_FOUND"}
     * </pre>
     *
     * <p>目标值不由请求体给（体里只有 {@code order_id}）——写成多少由服务层在事务内按在途占用现算
     * （与库存锁定账写口/只读复算口同一套算法）。整单全有或全无：任一行 CAS 更新影响 0 行 ⇒ 返回 409，
     * 整单不回写。
     *
     * <p>范围边界：只修锁定账方向；真实库存的补扣减不在本动作范围内。
     */
    @Operation(summary = "逐单库存偏差修复（受控执行，内部接口；L2 动作 reconcile_order_stock_delta 的写半）")
    @RequestMapping(value = "/order-stock-delta", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> orderStockDelta(
            @RequestBody(required = false) Map<String, Object> body) {
        try {
            Long orderId = readOrderId(body);
            OpsReconcileService.StockDeltaRepairOutcome out = opsReconcileService.repairOrderStockDelta(orderId);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("result", out.result);
            data.put("order_id", out.orderId);
            data.put("order_status", out.orderStatus);
            data.put("order_delete_status", out.orderDeleteStatus);
            data.put("updated_rows", out.updatedRows);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (OpsReconcileService.StockDeltaRepairRow r : out.rows) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("sku_id", r.skuId);
                row.put("lock_stock_before", r.lockStockBefore);
                row.put("target", r.target);
                row.put("updated_rows", r.updatedRows);
                row.put("protected_evidence_row", r.protectedEvidenceRow);
                rows.add(row);
            }
            data.put("rows", rows);
            data.put("outcome_code", out.outcomeCode);
            return ResponseEntity.ok(envelope(200, "OK", data));
        } catch (OpsReconcileServiceImpl.Rejected rejected) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("code", rejected.code);
            data.put("failed", rejected.failed == null ? new ArrayList<String>() : new ArrayList<>(rejected.failed));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("message", rejected.getMessage());
            data.put("detail", detail);
            return ResponseEntity.status(rejected.httpStatus)
                    .body(envelope(rejected.httpStatus, rejected.getMessage(), data));
        }
    }

    /**
     * 收货状态修复（受控执行，内部接口；L2 动作 {@code reconcile_receive_status} 执行件）。
     *
     * <pre>
     * POST /internal/ops/receive-status
     * Headers: X-Mall-Internal-Token
     * body { "order_id":9000012 }
     * → 200 {code:200, data:{result:"RECONCILED|ALREADY_CONSISTENT", order_id, status_before,
     *                        receive_time, updated_rows, outcome_code}}
     * → 409 {code:"PRECONDITION_FAILED|ORDER_NOT_RECEIVABLE|SOFT_DELETED|CONCURRENT_STATE_CHANGE", …}
     * → 404 {code:"ORDER_NOT_FOUND"}
     * </pre>
     *
     * <p>更新用 CAS 条件（与会员侧的条件更新同一套谓词）；幂等语义：订单已是收货完成态时零写入。
     */
    @Operation(summary = "收货状态修复（受控执行，内部接口；L2 动作 reconcile_receive_status 执行件）")
    @RequestMapping(value = "/receive-status", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> receiveStatus(
            @RequestBody(required = false) Map<String, Object> body) {
        try {
            Long orderId = readOrderId(body);
            OpsReconcileService.ReceiveStatusOutcome out = opsReconcileService.repairReceiveStatus(orderId);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("result", out.result);
            data.put("order_id", out.orderId);
            data.put("status_before", out.statusBefore);
            data.put("receive_time", out.receiveTime);
            data.put("updated_rows", out.updatedRows);
            data.put("outcome_code", out.outcomeCode);
            return ResponseEntity.ok(envelope(200, "OK", data));
        } catch (OpsReconcileServiceImpl.Rejected rejected) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("code", rejected.code);
            data.put("failed", rejected.failed == null ? new ArrayList<String>() : new ArrayList<>(rejected.failed));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("message", rejected.getMessage());
            data.put("detail", detail);
            return ResponseEntity.status(rejected.httpStatus)
                    .body(envelope(rejected.httpStatus, rejected.getMessage(), data));
        }
    }

    /**
     * 券额度补发/回收（受控执行，内部接口；L2 动作 {@code reconcile_coupon_quota}）。
     *
     * <pre>
     * POST /internal/ops/reconcile/coupon-quota
     * Headers: X-Mall-Internal-Token（/internal/** 前缀统一鉴权，本类不自建第二套凭据）
     * body { "coupon_id": 996001 }
     * → 200 {code:200, data:{result:"RECONCILED|ALREADY_CONSISTENT", coupon_id, count_before, receive_before,
     *                        history_rows, count_after, receive_after, quota_total_before, quota_total_after,
     *                        updated_rows, outcome_code}}
     * → 409 {code:"PRECONDITION_FAILED|CONCURRENT_STATE_CHANGE", …}
     * → 404 {code:"COUPON_NOT_FOUND", …}
     * </pre>
     *
     * <p>偏差值不由请求体给：体里只有 {@code coupon_id}（注册表 {@code params_schema} 声明的唯一入参），
     * 补多少/收多少由服务层按 {@code sms_coupon_history} 的行数复算——运维指定一个数在这个接口上没有入口
     * （与 {@code stock-lock-ledger} 同一约定）。
     *
     * <p>与订单粒度动作的差别：目标是券模板行不是订单，因此不走订单粒度的 {@code ops_lock_execution_auth}
     * 授权存储过程，与 {@code stock-lock-ledger} / {@code run_timeout_cancel_sweep} 同形。
     */
    @Operation(summary = "券额度补发/回收（受控执行，内部接口；L2 动作 reconcile_coupon_quota）")
    @RequestMapping(value = "/coupon-quota", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> couponQuota(
            @RequestBody(required = false) Map<String, Object> body) {
        try {
            OpsReconcileService.CouponQuotaOutcome out =
                    opsReconcileService.reconcileCouponQuota(readLong(body, "coupon_id"));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("result", out.result);
            data.put("coupon_id", out.couponId);
            data.put("count_before", out.countBefore);
            data.put("receive_before", out.receiveBefore);
            data.put("history_rows", out.historyRows);
            data.put("count_after", out.countAfter);
            data.put("receive_after", out.receiveAfter);
            data.put("quota_total_before", out.quotaTotalBefore);
            data.put("quota_total_after", out.quotaTotalAfter);
            data.put("updated_rows", out.updatedRows);
            data.put("outcome_code", out.outcomeCode);
            return ResponseEntity.ok(envelope(200, "OK", data));
        } catch (OpsReconcileServiceImpl.Rejected rejected) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("code", rejected.code);
            data.put("failed", rejected.failed == null ? new ArrayList<String>() : new ArrayList<>(rejected.failed));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("message", rejected.getMessage());
            data.put("detail", detail);
            return ResponseEntity.status(rejected.httpStatus)
                    .body(envelope(rejected.httpStatus, rejected.getMessage(), data));
        }
    }

    /** 体里的 {@code sku_id} 只认整数；缺失或非整数一律交回服务层按缺参拒绝（错误码只在服务层定义，避免两处各出一套）。 */
    private static Long readSkuId(Map<String, Object> body) {
        return readLong(body, "sku_id");
    }

    /** 体里的 {@code order_id} 只认整数（与 {@link #readSkuId} 同一约定）。 */
    private static Long readOrderId(Map<String, Object> body) {
        return readLong(body, "order_id");
    }

    /**
     * 退款结果对账（受控执行，内部接口；L2 动作 {@code reconcile_refund_status}）。
     *
     * <pre>
     * POST /internal/ops/reconcile/refund-status
     * Headers: X-Mall-Internal-Token（/internal/** 前缀统一鉴权）
     * body { "apply_id": 996001 }
     * → 200 {code:200, data:{result:"RECONCILED|REFUND_FAILED_CONFIRMED|ALREADY_CONSISTENT|UNKNOWN",
     *                        apply_id, refund_status_before, refund_status_after, channel_answer, channel, updated_rows, outcome_code}}
     * → 409 {code:"PRECONDITION_FAILED|REFUND_TRADE_NO_MISSING|REFUND_NOT_PENDING", …}
     * → 404 {code:"REFUND_APPLY_NOT_FOUND", …}
     * </pre>
     *
     * <p>权威结果以支付通道查询为准（{@code RefundChannel#queryRefunded}，按幂等号查询），不能拿申请单
     * 原状当答案；{@code UNKNOWN}（通道说不清）是合法终态，此时保持 refund_status=0 原状，不做猜测。
     * 开发/测试环境走 {@code mall.refund.channel=local} 本地桩，此时结果未经真实支付通道验证。
     */
    @Operation(summary = "退款结果对账（受控执行，内部接口；L2 动作 reconcile_refund_status）")
    @RequestMapping(value = "/refund-status", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> refundStatus(
            @RequestBody(required = false) Map<String, Object> body) {
        try {
            OpsReconcileService.RefundStatusOutcome out =
                    opsReconcileService.reconcileRefundStatus(readLong(body, "apply_id"));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("result", out.result);
            data.put("apply_id", out.applyId);
            data.put("refund_status_before", out.refundStatusBefore);
            data.put("refund_status_after", out.refundStatusAfter);
            data.put("channel_answer", out.channelAnswer);
            data.put("channel", out.channel);
            data.put("updated_rows", out.updatedRows);
            data.put("outcome_code", out.outcomeCode);
            return ResponseEntity.ok(envelope(200, "OK", data));
        } catch (OpsReconcileServiceImpl.Rejected rejected) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("code", rejected.code);
            data.put("failed", rejected.failed == null ? new ArrayList<String>() : new ArrayList<>(rejected.failed));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("message", rejected.getMessage());
            data.put("detail", detail);
            return ResponseEntity.status(rejected.httpStatus)
                    .body(envelope(rejected.httpStatus, rejected.getMessage(), data));
        }
    }


    /** 内部口的 id 类参数一律「只认整数」：{@code null}/非数字都交回服务层按缺参拒（与 {@link #readSkuId} 同一套错误码）。 */
    private static Long readLong(Map<String, Object> body, String key) {
        Object raw = body == null ? null : body.get(key);
        if (raw instanceof Number) {
            return ((Number) raw).longValue();
        }
        if (raw != null) {
            try {
                return Long.valueOf(String.valueOf(raw).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Map<String, Object> envelope(int code, String message, Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("data", data);
        return body;
    }
}
