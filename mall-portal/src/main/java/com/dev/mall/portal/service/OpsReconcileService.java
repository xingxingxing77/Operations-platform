package com.dev.mall.portal.service;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * MallOps **受控修复执行**（`Plan1/04` §B2；L2 动作 `reconcile_order_payment` 的 portal 侧入口）。
 *
 * <p>契约要点（本接口只声明形状，实现见 {@code OpsReconcileServiceImpl}）：
 * <ul>
 *   <li>入口 = <b>内部令牌</b>保护的 `POST /internal/ops/reconcile/order-payment`（`/internal/**` 由既有
 *       {@code InternalAuthInterceptor} 自动保护，⛔ 本接口不自建第二套凭据校验）；</li>
 *   <li>🔴 <b>执行依据一律取自授权过程的冻结返回值</b> —— 请求体只作「入口身份线索」，
 *       ⛔ 请求体里的 `order_id`/`plan_id`/`plan_version` 同名字段**不得覆盖**冻结值（v1.9/v1.10 定稿）；</li>
 *   <li>失败一律**整事务回滚、零部分生效**；⛔ 任何失败都不自动重试。</li>
 * </ul>
 */
public interface OpsReconcileService {

    /** 请求体（04 §B2）。⚠️ 仅作入口身份线索 —— 真正的执行依据见 {@link #reconcile} 的说明。 */
    class Request {
        // 🔴 契约（04 §B2）用 snake_case（`order_id`/`expect_amount`/…），Java 字段是 camelCase
        //    ⇒ 逐字段显式 `@JsonProperty`（本仓未开全局 SNAKE_CASE 策略，不显式标注就绑不上）
        @JsonProperty("order_id")
        public Long orderId;
        @JsonProperty("expect_amount")
        public String expectAmount;
        @JsonProperty("plan_id")
        public Long planId;
        @JsonProperty("execution_id")
        public Long executionId;
        @JsonProperty("plan_version")
        public Integer planVersion;
        @JsonProperty("expect_fence")
        public Integer expectFence;
    }

    /** 成功侧结果（04 §B2 的 200 形状：`RECONCILED` / `IDEMPOTENT_SKIP` / `ALREADY_PAID_OTHER`）。 */
    class Outcome {
        public String result;
        public Integer orderStatus;
        public String paymentTime;
        public Boolean stockDeducted;
        /** 与 `status` 分离的结论位（04 §B2：⛔ 不把「他方完成」记成「本次修复成功」） */
        public String outcomeCode;
    }

    /**
     * 券归还结果（L1 动作 `return_coupon_by_order`，卡 M10 启用段）。
     *
     * <p>语义：`use_status` 条件写天然幂等 ⇒ 0 行 = 「这一单本来没用券，或已经退过了」= **非异常**（注册表 `recovery_policy`）。
     */
    class CouponOutcome {
        /** `RECONCILED`（本次真归还了券）/ `NOTHING_TO_RETURN`（0 行 = 无券或已归还，非异常）。 */
        public String result;
        /** 本次实际改动的 `sms_coupon_history` 行数。 */
        public Integer returnedRows;
        /** 与 `result` 同名，供网关侧读 `outcome_code`（形制同 §B2）。 */
        public String outcomeCode;
    }

    /**
     * 执行一次订单支付修复。
     *
     * @param request        请求体（⚠️ 同名字段不得覆盖授权过程返回的冻结命令字段）
     * @param idempotencyKey 请求头 `X-Mall-Idempotency-Key` = `{plan_id}:{action}:{attempt}`；
     *                       门内以**授权过程返回的** `idempotency_key` 为准做回执核验（⛔ 不用请求头里的字面量）
     */
    Outcome reconcile(Request request, String idempotencyKey);

    /**
     * 执行一次「按订单归还券」（L1 动作 `return_coupon_by_order`，卡 M10 启用段）。
     *
     * <p>与 {@link #reconcile} 共用同一套授权锁（`ops_lock_execution_auth`）：执行依据取冻结字段的 `order_id`，
     * 并**额外核对冻结列 `action` 就是本动作** —— 防「执行 B 却调 A 的端点」（与网关侧 `EXECUTORS` 分派同向的第二道）。
     */
    CouponOutcome returnCoupon(Request request, String idempotencyKey);

    /**
     * 锁定账修复结果（L2 动作 `reconcile_stock_lock_ledger`，MO-M11-6b / D104-1）。
     *
     * <p>🔴 目标值不是调用方给的（注册表 `params_schema` 只声明 `sku_id`）：由本口**按 Σ在途 重算**得出，
     * 调用方只能点名「修哪个 SKU」，点不出「修成几」—— 那正是 8.51 当初把写口卡住的原因。
     */
    class StockLockOutcome {
        /** `RECONCILED`（本次真回写了）/ `ALREADY_CONSISTENT`（账面已等于 Σ在途，0 行、非异常）。 */
        public String result;
        public Long skuId;
        /** 本次读到的改前现值（前后对账差值可复算：注册表 `verifier` 的第二句）。 */
        public Integer lockStockBefore;
        /** 重算出的 Σ在途 = 回写后的账面值。 */
        public Integer inflight;
        public Integer updatedRows;
        /** 与 `result` 同名，供网关侧读 `outcome_code`（形制同 §B2）。 */
        public String outcomeCode;
    }

    /**
     * 执行一次「库存锁定账修复」（L2 动作 `reconcile_stock_lock_ledger`，MO-M11-6b / D104-1）。
     *
     * <p>🔴 与 {@link #reconcile} / {@link #returnCoupon} 不同：本动作**没有单订单目标**（目标是 sku 行）
     * ⇒ ⛔ 不套订单粒度的 `ops_lock_execution_auth`（该过程入参含 `p_order_id` 且逐项核对）。受控 =
     * `/internal/**` 前缀门 + `mall.ops.enabled` 门控 + SQL 里的证据行硬拒，与 `run_timeout_cancel_sweep`
     * （MO-M11card4）同形，理由记在注册表该动作的 `lock_rule`。
     *
     * @param skuId 请求体 `sku_id`；{@code null}/&lt;1 ⇒ 409 `SKU_ID_REQUIRED|SKU_ID_INVALID`
     */
    StockLockOutcome reconcileStockLockLedger(Long skuId);
}
