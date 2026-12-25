package com.dev.mall.portal.ops.controller;

import com.dev.mall.portal.ops.service.OpsOrderCloseService;
import com.dev.mall.portal.ops.service.impl.OpsOrderCloseServiceImpl;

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
 * 已支付订单收尾关闭的内部接口：把一笔已支付但流程中断的订单推进到终态（关闭）。
 *
 * <pre>
 * POST /internal/ops/orders/close
 * Headers: X-Mall-Internal-Token（/internal/** 前缀由内部令牌统一校验，本类不自建第二套凭据）
 *          X-Mall-Idempotency-Key（可选，仅用于留痕；幂等由订单状态的 CAS 更新保证）
 * body { "order_id":1024, "expect_status":1 }
 * → 200 {code:200, data:{result:"CLOSED", order_id, order_status:4, changed:true}}
 * → 200 {code:200, data:{result:"IDEMPOTENT_SKIP", order_id, order_status:4, changed:false}}
 * → 404 {code:"ORDER_NOT_FOUND", failed:["ORDER_MISSING"]}
 * → 409 {code:"PRECONDITION_FAILED", failed:["EXPECT_STATUS_OUT_OF_SCOPE"]}
 * → 409 {code:"CONCURRENT_STATE_CHANGE", failed:["ORDER_NOT_EXPECTED_STATUS"]}
 * </pre>
 *
 * <p>边界：本接口只改订单状态，不释放库存锁、不退优惠券、不冲正积分——
 * 那三件各自是独立的注册动作，由运维工作流按既定恢复顺序编排，本接口只是其中收尾的一步。
 *
 * <p>门控：整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}，与 {@code InternalOpsReconcileController}
 * 用同一个开关；开关关闭时整组路由不注册（表现为 404）。
 */
@Controller
@Hidden
@Tag(name = "InternalOpsOrderCloseController", description = "M12a 已支付订单收口（内部接口，服务间调用）")
@RequestMapping("/internal/ops/orders")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class InternalOpsOrderCloseController {

    @Autowired
    private OpsOrderCloseService opsOrderCloseService;

    /**
     * 关闭一笔已支付订单。成功返回 {@code CLOSED} 或 {@code IDEMPOTENT_SKIP}；
     * 业务拒绝（订单不存在、前置状态不符、并发状态变化）按 {@code Rejected} 携带的 HTTP 状态码返回结构化错误，不抛 500。
     */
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
            // 把「本次实际执行了关闭」与「他方已先行完成」在结果码上分开：ALREADY_PAID_OTHER 与
            // IDEMPOTENT_SKIP 分列，不把「他方完成」记为本次修复成功。
            // 网关只读顶层的 outcome_code（不解析 data.result），所以必须在这里补上这个字段。
            data.put("outcome_code", "IDEMPOTENT_SKIP".equals(out.result) ? "ALREADY_PAID_OTHER" : "RECONCILED");
            return ResponseEntity.ok(envelope(200, "OK", data));
        } catch (OpsOrderCloseServiceImpl.Rejected rejected) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("code", rejected.code);
            data.put("failed", rejected.failed == null ? new ArrayList<String>() : new ArrayList<>(rejected.failed));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("message", rejected.getMessage());
            if (idempotencyKey != null) {
                // 仅留痕（响应里带回调用方给的键，便于与网关执行记录对账）；幂等判定不依赖它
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
