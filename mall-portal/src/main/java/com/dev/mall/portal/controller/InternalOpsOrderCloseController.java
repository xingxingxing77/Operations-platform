package com.dev.mall.portal.controller;

import com.dev.mall.portal.service.OpsOrderCloseService;
import com.dev.mall.portal.service.impl.OpsOrderCloseServiceImpl;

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
import java.util.Map;

/**
 * G-1（MO-M12a）：**已支付订单收口**的 portal 侧内部入口（M12 工作流 S5 的落点）。
 *
 * <pre>
 * POST /internal/ops/orders/close
 * Headers: X-Mall-Internal-Token（/internal/** 前缀门，本类不自建第二套凭据校验）
 *          X-Mall-Idempotency-Key（可选，只留痕；幂等由 CAS 承担 —— 见细化稿 §6-4）
 * body { "order_id":1024, "expect_status":1 }
 * → 200 {code:200, data:{result:"CLOSED", order_id, order_status:4, changed:true}}
 * → 200 {code:200, data:{result:"IDEMPOTENT_SKIP", order_id, order_status:4, changed:false}}
 * → 404 {code:"ORDER_NOT_FOUND", failed:["ORDER_MISSING"]}
 * → 409 {code:"PRECONDITION_FAILED", failed:["EXPECT_STATUS_OUT_OF_SCOPE"]}
 * → 409 {code:"CONCURRENT_STATE_CHANGE", failed:["ORDER_NOT_EXPECTED_STATUS"]}
 * </pre>
 *
 * <p>🔴 边界（卡面原文）：本口**只改订单状态**，⛔ 不释放库存锁 / ⛔ 不退券 / ⛔ 不冲正积分 ——
 * 那三件各自是独立注册动作（S2~S4），在工作流层按 S1→S4→S2→S3→S5→S6 的恢复序编排。
 *
 * <p>门控：整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}（与 `InternalOpsReconcileController` 同口径）。
 */
@Controller
@Hidden
@Tag(name = "InternalOpsOrderCloseController", description = "M12a 已支付订单收口（内部接口，服务间调用）")
@RequestMapping("/internal/ops/orders")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class InternalOpsOrderCloseController {

    @Autowired
    private OpsOrderCloseService opsOrderCloseService;

    @Operation(summary = "已支付订单收口（受控执行，内部接口；M12 S5）")
    @RequestMapping(value = "/close", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> close(
            @RequestBody(required = false) OpsOrderCloseService.OrderCloseRequest request,
            @RequestHeader(value = "X-Mall-Idempotency-Key", required = false) String idempotencyKey) {
        try {
            OpsOrderCloseService.Outcome out = opsOrderCloseService.close(request);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("result", out.result);
            data.put("order_id", out.orderId);
            data.put("order_status", out.orderStatus);
            data.put("changed", out.changed);
            // 🔴 R3（B-04）：把「本次收口的」与「他方完成的」在**结果码**上分开（04 §A1 / 契约第 341 行：
            //    ALREADY_PAID_OTHER 与 IDEMPOTENT_SKIP 分列，⛔ 不把「他方完成」记为本次修复成功）。
            //    网关读顶层 `outcome_code`（它不认识 data.result）⇒ 不在这里补，B-04 那条"他方完成计入成功"关不掉。
            data.put("outcome_code", "IDEMPOTENT_SKIP".equals(out.result) ? "ALREADY_PAID_OTHER" : "RECONCILED");
            return ResponseEntity.ok(envelope(200, "OK", data));
        } catch (OpsOrderCloseServiceImpl.Rejected rejected) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("code", rejected.code);
            data.put("failed", rejected.failed == null ? new ArrayList<String>() : new ArrayList<>(rejected.failed));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("message", rejected.getMessage());
            if (idempotencyKey != null) {
                // 只留痕（响应里带回调用方给的键，便于与网关 execution 行对账）；⛔ 不参与判定
                detail.put("idempotency_key", idempotencyKey);
            }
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
