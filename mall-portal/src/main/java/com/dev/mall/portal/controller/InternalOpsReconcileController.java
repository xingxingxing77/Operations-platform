package com.dev.mall.portal.controller;

import com.dev.mall.portal.service.OpsReconcileService;
import com.dev.mall.portal.service.impl.OpsReconcileServiceImpl;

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
 * MallOps **受控修复执行**的 portal 侧入口（`Plan1/04` §B2，逐字照契约）。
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
 * <p>🔴 受控那一半靠**既有**机制：路径在 {@code /internal/**} 下 ⇒ {@code InternalAuthInterceptor} 自动要
 * {@code X-Mall-Internal-Token}（⛔ 本类不自建第二套凭据校验）；整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}
 * ⇒ 门控关闭时路由不注册（404 语义）。
 *
 * <p>⛔ 本类**不写业务逻辑**（卡禁做项）：请求体反序列化 → 交给 Service → 把结果/拒绝转成契约要求的响应形状；
 * 所有判定都在 {@code OpsReconcileServiceImpl} 的事务里做。
 *
 * <p>⚠️ 请求体里的 {@code order_id}/{@code plan_id}/{@code plan_version} 只作**入口身份线索** ——
 * 真正的执行依据取自授权过程返回的冻结命令字段（04 §B2 v1.9/v1.10）。
 */
@Controller
@Hidden
@Tag(name = "InternalOpsReconcileController", description = "MallOps 受控修复执行（内部接口，服务间调用）")
@RequestMapping("/internal/ops/reconcile")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class InternalOpsReconcileController {

    @Autowired
    private OpsReconcileService opsReconcileService;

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

    private static Map<String, Object> envelope(int code, String message, Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("data", data);
        return body;
    }
}
