package com.dev.mall.admin.ops.repair;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 修复计划 dry-run 的业务层（F-P3-5 从 {@code OpsRepairDryRunController} 原样搬出）。
 *
 * <p><b>只读是硬约束</b>：本类全程只读——before 照实读现库行、after 来自 {@code actions.yaml}
 * 该动作 lock_rule 的注册契约、影响行数 = 用与 CAS 完全相同的 WHERE 现数。⛔ 不发
 * INSERT/UPDATE/DELETE，也不落执行审计行。SQL 在 {@link OpsRepairDryRunRepository}；
 * 接口类只留取登录人、查权限、转交与读取失败的响应。
 *
 * <p>读取失败抛出的 {@code DataAccessException} 不在本类吞掉，由接口类还原原来的
 * 「DRY_RUN_READ_FAILED：…」响应（该文案的既有隐患见 `方案/代码精细化/02-重构隐患与待统一修复.md` F3-R10）。
 */
@Service
public class OpsRepairDryRunService {

    /** 只读支持集（登记事实）：R1b 起与执行期复验同步扩到 7 个动作。 */
    public static final Set<String> SUPPORTED = Set.of(
            "close_paid_order", "reconcile_receive_status", "execute_approved_refund",
            "reconcile_order_payment", "reconcile_stock_lock_ledger",
            "reconcile_order_stock_delta", "handle_return_apply");

    private static final IErrorCode PLAN_NOT_FOUND = error(404, "PLAN_NOT_FOUND");
    private static final IErrorCode DRY_RUN_PARAMS_INVALID = error(409, "DRY_RUN_PARAMS_INVALID");

    private final OpsRepairDryRunRepository repository;

    public OpsRepairDryRunService(OpsRepairDryRunRepository repository) {
        this.repository = repository;
    }

    /** dry-run 预览：只读；无派生/未登记动作诚实回 supported=false，不冒充。 */
    public CommonResult<Map<String, Object>> dryRun(long planId) {
        Map<String, Object> plan = repository.readPlanRow(planId);
        if (plan == null) {
            return CommonResult.failed(PLAN_NOT_FOUND);
        }
        String action = String.valueOf(plan.get("action"));
        Long orderId = parseLong(plan.get("order_id_raw"));
        Long applyId = parseLong(plan.get("apply_id_raw"));
        Long skuId = parseLong(plan.get("sku_id_raw"));
        Integer expectStatus = parseInteger(plan.get("expect_status_raw"));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("plan_id", planId);
        data.put("action", action);
        data.put("readonly", true);
        if (!SUPPORTED.contains(action)) {
            data.put("supported", false);
            data.put("reason", "该动作未登记 dry-run 预览（支持集由测试闸双向钉死）");
            return CommonResult.success(data);
        }
        switch (action) {
            case "close_paid_order": {
                if (orderId == null) {
                    return CommonResult.failed(DRY_RUN_PARAMS_INVALID);
                }
                if (expectStatus == null || (expectStatus != 1 && expectStatus != 2)) {
                    return CommonResult.failed(DRY_RUN_PARAMS_INVALID);
                }
                data.put("target", Map.of("order_id", orderId));
                data.put("supported", true);
                data.put("where_contract", "id = ? AND status = " + expectStatus + " AND delete_status = 0");
                data.put("before", repository.closePaidOrderBefore(orderId, expectStatus));
                data.put("after", Map.of("status", 4,
                        "_source", "actions.yaml close_paid_order.lock_rule（verifier C1 重读 status=4）"));
                break;
            }
            case "reconcile_receive_status": {
                if (orderId == null) {
                    return CommonResult.failed(DRY_RUN_PARAMS_INVALID);
                }
                data.put("target", Map.of("order_id", orderId));
                data.put("supported", true);
                data.put("where_contract", "id = ? AND status = 2 AND delete_status = 0");
                data.put("before", repository.receiveStatusBefore(orderId));
                data.put("after", Map.of("status", 3, "confirm_status", 1, "receive_time", "<本次 CAS 时刻>",
                        "_source", "actions.yaml reconcile_receive_status.lock_rule（verifier 重读三件）"));
                break;
            }
            case "reconcile_order_payment": {
                if (orderId == null) {
                    return CommonResult.failed(DRY_RUN_PARAMS_INVALID);
                }
                data.put("target", Map.of("order_id", orderId));
                data.put("supported", true);
                data.put("where_contract", "id = ? AND status = 0 AND delete_status = 0");
                data.put("before", repository.orderPaymentBefore(orderId));
                data.put("after", Map.of("status", 1, "payment_time", "<本次 CAS 时刻>",
                        "_source", "actions.yaml reconcile_order_payment.lock_rule（verifier V1/V2/V4 重读）"));
                break;
            }
            case "execute_approved_refund": {
                if (applyId == null) {
                    return CommonResult.failed(DRY_RUN_PARAMS_INVALID);
                }
                data.put("target", Map.of("apply_id", applyId));
                data.put("supported", true);
                data.put("where_contract", "id = ? AND status = 2 AND refund_trade_no IS NULL");
                data.put("before", repository.approvedRefundBefore(applyId));
                data.put("after", Map.of("refund_status", 1, "refund_trade_no", "<本次幂等号>",
                        "_source", "actions.yaml execute_approved_refund.lock_rule（bindRefundTrade 幂等闸）"));
                break;
            }
            case "handle_return_apply": {
                if (applyId == null) {
                    return CommonResult.failed(DRY_RUN_PARAMS_INVALID);
                }
                data.put("target", Map.of("apply_id", applyId));
                data.put("supported", true);
                data.put("where_contract", "id = ? AND status = 0");
                data.put("before", repository.returnApplyBefore(applyId));
                data.put("after", Map.of("status", 1, "handle_man", "ops:<executionId>",
                        "_source", "actions.yaml handle_return_apply.lock_rule（M11 工单 11-2）"));
                break;
            }
            case "reconcile_stock_lock_ledger": {
                if (skuId == null) {
                    return CommonResult.failed(DRY_RUN_PARAMS_INVALID);
                }
                data.put("target", Map.of("sku_id", skuId));
                data.put("supported", true);
                data.put("where_contract", "id = ? AND id NOT IN (98,102)");
                data.put("before", repository.stockLockBefore(skuId));
                data.put("after", Map.of(
                        "lock_stock", repository.sumInTransitQuantity(skuId),
                        "_source", "actions.yaml reconcile_stock_lock_ledger.lock_rule（按 Σ在途 重算）"));
                break;
            }
            case "reconcile_order_stock_delta": {
                if (orderId == null) {
                    return CommonResult.failed(DRY_RUN_PARAMS_INVALID);
                }
                data.put("target", Map.of("order_id", orderId));
                data.put("supported", true);
                data.put("where_contract", "o.id = ?；逐 sku 全有或全无，证据行 98/102 硬拒");
                data.put("before", repository.orderStockDeltaBefore(orderId));
                data.put("after", Map.of("lock_stock", "逐 sku = Σ在途（见 before 的 sku_id；证据行硬拒）",
                        "_source", "actions.yaml reconcile_order_stock_delta.lock_rule（全单全有或全无）"));
                break;
            }
            default:
                return CommonResult.failed(DRY_RUN_PARAMS_INVALID);
        }
        data.put("affected_rows_estimate", ((List<?>) data.get("before")).size());
        return CommonResult.success(data);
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

    private static IErrorCode error(long code, String message) {
        return new IErrorCode() {
            @Override
            public long getCode() {
                return code;
            }

            @Override
            public String getMessage() {
                return message;
            }
        };
    }
}
