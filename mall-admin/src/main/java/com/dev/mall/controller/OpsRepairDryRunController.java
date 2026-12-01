package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.OpsPermissionChecker;
import com.dev.mall.service.UmsAdminService;
import com.dev.mall.common.api.IErrorCode;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MallOps 修复计划 dry-run（P6-1）：只读预览「这条计划会改什么」，给审批页的影响面。
 *
 * <p><b>只读是硬约束</b>：本口全程 SELECT——before 照实读现库行、after 来自 {@code actions.yaml}
 * 该动作 lock_rule 的注册契约（写目标态、不冒充执行结果——执行后以 verifier 重读为准）、
 * 影响行数 = 用与 CAS 完全相同的 WHERE 现数。⛔ 不发 INSERT/UPDATE/DELETE，也不落执行审计行
 * （dry-run 不是执行，进审计反而是假账）。
 *
 * <p><b>支持集是登记事实</b>：R1b 起与执行期复验同步登记 7 个动作（close/receive/payment/refund/
 * handle_return/stock_lock/order_stock_delta）；其余动作回 {@code supported=false} 并给原因。
 * 支持集由 {@code OpsRepairDryRunShapeTest} 双向钉死——扩集 = switch 加分支 + 改闸声明理由。
 */
@Controller
@Hidden
@Tag(name = "OpsRepairPlanDryRunController", description = "MallOps 修复计划 dry-run（只读影响预览）")
@RequestMapping("/ops/repair-plans")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsRepairDryRunController {

    private static final IErrorCode PLAN_NOT_FOUND = error(404, "PLAN_NOT_FOUND");
    private static final IErrorCode DRY_RUN_PARAMS_INVALID = error(409, "DRY_RUN_PARAMS_INVALID");

    /** 只读支持集（登记事实，见类注）：R1b 起与执行期复验同步扩到 7 个动作。 */
    static final Set<String> SUPPORTED = Set.of(
            "close_paid_order", "reconcile_receive_status", "execute_approved_refund",
            "reconcile_order_payment", "reconcile_stock_lock_ledger",
            "reconcile_order_stock_delta", "handle_return_apply");

    /** 资源位校验的用户源：与 repair-plan/workflow 写口家族同源（静态闸 OpsWriteEndpointPermissionGateTest 钉住）。 */
    @Autowired
    private UmsAdminService umsAdminService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** dry-run 预览：只读；无派生/未登记动作诚实回 supported=false，不冒充。 */
    @Operation(summary = "修复计划 dry-run（只读影响预览；⛔ 不写库不落审计）")
    @RequestMapping(value = "/{planId}/dry-run", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> dryRun(@PathVariable("planId") long planId) {
        // 🔴 ops 写口家族的资源位校验（静态闸钉住）：dry-run 虽只读，但 POST 形制按写口守卫对待
        UserDto opsUser = umsAdminService.getCurrentUserDto();
        if (opsUser == null) {
            return CommonResult.failed(error(401, "OPS_LOGIN_REQUIRED"));
        }
        if (!OpsPermissionChecker.granted(opsUser, OpsPermissionChecker.Kind.EXECUTE)) {
            return CommonResult.failed(error(403, OpsPermissionChecker.denyMessage()));
        }
        Map<String, Object> plan = readPlanRow(planId);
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
        try {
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
                    data.put("before", jdbcTemplate.queryForList(
                            "SELECT id, order_sn, status, pay_amount, delete_status FROM oms_order"
                                    + " WHERE id = ? AND status = ? AND delete_status = 0", orderId, expectStatus));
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
                    data.put("before", jdbcTemplate.queryForList(
                            "SELECT id, order_sn, status, confirm_status, delete_status FROM oms_order"
                                    + " WHERE id = ? AND status = 2 AND delete_status = 0", orderId));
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
                    data.put("before", jdbcTemplate.queryForList(
                            "SELECT id, order_sn, status, pay_amount, payment_time, delete_status FROM oms_order"
                                    + " WHERE id = ? AND status = 0 AND delete_status = 0", orderId));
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
                    data.put("before", jdbcTemplate.queryForList(
                            "SELECT id, order_id, status, refund_status, refund_trade_no, company_no"
                                    + " FROM oms_order_return_apply"
                                    + " WHERE id = ? AND status = 2 AND refund_trade_no IS NULL", applyId));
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
                    data.put("before", jdbcTemplate.queryForList(
                            "SELECT id, order_id, status, handle_man, return_amount FROM oms_order_return_apply"
                                    + " WHERE id = ? AND status = 0", applyId));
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
                    data.put("before", jdbcTemplate.queryForList(
                            "SELECT id, stock, IFNULL(lock_stock, 0) AS lock_stock FROM pms_sku_stock"
                                    + " WHERE id = ? AND id NOT IN (98,102)", skuId));
                    data.put("after", Map.of(
                            "lock_stock", jdbcTemplate.queryForObject(
                                    "SELECT IFNULL(SUM(i.product_quantity), 0) FROM oms_order_item i"
                                            + " JOIN oms_order o ON o.id = i.order_id"
                                            + " WHERE o.status = 0 AND IFNULL(o.delete_status, 0) = 0"
                                            + " AND i.product_sku_id = ?", Integer.class, skuId),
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
                    data.put("before", jdbcTemplate.queryForList(
                            "SELECT o.id AS order_id, o.status AS order_status,"
                                    + " IFNULL(o.delete_status, 0) AS order_delete_status,"
                                    + " i.product_sku_id AS sku_id, i.product_quantity AS quantity, s.lock_stock"
                                    + " FROM oms_order o"
                                    + " LEFT JOIN oms_order_item i ON i.order_id = o.id"
                                    + " LEFT JOIN pms_sku_stock s ON s.id = i.product_sku_id"
                                    + " WHERE o.id = ? ORDER BY i.product_sku_id", orderId));
                    data.put("after", Map.of("lock_stock", "逐 sku = Σ在途（见 before 的 sku_id；证据行硬拒）",
                            "_source", "actions.yaml reconcile_order_stock_delta.lock_rule（全单全有或全无）"));
                    break;
                }
                default:
                    return CommonResult.failed(DRY_RUN_PARAMS_INVALID);
            }
            data.put("affected_rows_estimate", ((List<?>) data.get("before")).size());
        } catch (org.springframework.dao.DataAccessException e) {
            return CommonResult.failed(error(500, "DRY_RUN_READ_FAILED：" + e.getMessage()));
        }
        return CommonResult.success(data);
    }

    /** 计划行读取（与本控制器预检/审批同源）：plan 404 = 无此计划，⛔ 不猜。 */
    private Map<String, Object> readPlanRow(long planId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT p.id, p.action, p.status, p.params,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.order_id')) AS order_id_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.apply_id')) AS apply_id_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.sku_id')) AS sku_id_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.expect_status')) AS expect_status_raw"
                        + " FROM ops_repair_plan p WHERE p.id = ?", planId);
        return rows.isEmpty() ? null : rows.get(0);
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
