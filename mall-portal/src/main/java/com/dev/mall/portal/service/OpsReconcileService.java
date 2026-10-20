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

    /**
     * 逐单复算的一行（L2 动作 {@code reconcile_order_stock_delta} 的**复算半**，MO-D104-3b）。
     * 一行 = 一个 sku（同单多行同 sku 已合并）。
     */
    class StockDeltaRow {
        public Long skuId;
        /** 本单这几个 sku 的商品量合计。 */
        public Integer quantity;
        /**
         * 本单对该 sku 锁定账的**应有贡献**：订单未付款且未软删 ⇒ = {@code quantity}，其余（已付/已关/已取消/软删）⇒ 0。
         * 🔴 这一列才是「逐单」的意义所在：Σ在途只给出一总数，而运维要的是「这个偏差是不是这单造成的」。
         */
        public Integer expectedLockContribution;
        /** 该 sku 的全库 Σ在途（与 D104-1 那枚写口**同一条 SQL** ⇒ 两边算出来的目标值必然相等）。 */
        public Integer inflight;
        /** 该 sku 行 {@code lock_stock} 现值（行不存在 ⇒ null）。 */
        public Integer lockStock;
        /**
         * {@code inflight - lockStock}；证据行（sku 98/102）与读不到行的情况一律 {@code null} =
         * 「本口对这一行不出结论」，⛔ 不是 0。
         */
        public Integer lockDelta;
        /** sku ∈ {98,102}：{@code lock_stock} 的 -24/-8 是改前无守卫 SQL 的一手证据（AGENTS.md §2）。 */
        public Boolean protectedEvidenceRow;
    }

    /** 逐单复算结果（⚠️ 只读，不回写；写口仍缺，见 {@link #inspectOrderStockDelta}）。 */
    class StockDeltaOutcome {
        /**
         * {@code CONSISTENT}（每行 delta 都为 0）/ {@code DEVIATION_FOUND}（至少一行非 0）/
         * {@code NO_STOCK_ROWS}（订单存在但没有商品行 ⇒ 对锁定账的贡献恒为 0，本身不是异常）。
         * 🔴 证据行不参与这个判定：它们只可能被标成 {@code protectedEvidenceRow=true} 且 {@code lockDelta=null}。
         */
        public String result;
        public Long orderId;
        public Integer orderStatus;
        public Integer orderDeleteStatus;
        public java.util.List<StockDeltaRow> rows;
        /** 与 {@code result} 同名，供网关侧读 {@code outcome_code}（形制同 §B2）。 */
        public String outcomeCode;
    }

    /**
     * 执行一次「逐单库存偏差复算」（L2 动作 {@code reconcile_order_stock_delta} 的复算半，MO-D104-3b）。
     *
     * <p>🔴 <b>本口一行都不写</b>：注册表那枚动作的 {@code lock_rule} 要的是「带
     * {@code stock>=n AND lock_stock>=n} 守卫的写口」，那半件仍未建 ⇒ 动作的
     * {@code status} 照旧 {@code needs_api}、{@code enabled} 照旧 {@code false}。
     * 本口交付的是「<b>偏差能不能被复现地算出来、并且归因到单</b>」这一格（流程件 §1 3b 的判据原文）。
     *
     * <p>⛔ 也不套订单粒度的 {@code ops_lock_execution_auth}：那是「执行一次修复」的授权锁，而本口不执行任何东西；
     * 受控 = {@code /internal/**} 前缀门 + {@code mall.ops.enabled} 门控，与只读对账口同形。
     *
     * @param orderId 请求参数 {@code order_id}；{@code null}/&lt;1 ⇒ 409 {@code ORDER_ID_REQUIRED|ORDER_ID_INVALID}；
     *                订单不存在 ⇒ 404 {@code ORDER_NOT_FOUND}
     */
    StockDeltaOutcome inspectOrderStockDelta(Long orderId);

    /**
     * 执行一次「逐单库存偏差**修复**」（L2 动作 {@code reconcile_order_stock_delta} 的**写半**，
     * MO-M11-6c / 工单 11-6；2026-10-19 用户授权）。
     *
     * <p>🔴 <b>目标值 ⛔ 不由请求体给</b>（与 {@link #reconcileStockLockLedger} 同一条铁律）：体里只有
     * {@code order_id}，写成多少由服务层在事务内按 Σ在途 现算 —— 口径与 D104-1 写口/只读复算口
     * <b>逐字同源</b>（未付款且未软删才占锁）。偏差行的修复 = 把该 sku 的 {@code lock_stock} CAS 回
     * Σ在途（{@code expectCurrent} = 本事务刚读到的现值），全单**全有或全无**：任一行 CAS 0 行
     * ⇒ 整单 409 {@code CONCURRENT_STATE_CHANGE}，⛔ 拿半截现场交账。
     *
     * <p>🟠 <b>范围定界（8.51，照实记）</b>：本口只修**锁定账方向**（lock_stock → Σ在途）。
     * C-3 那条 TODO 里的 {@code stock>=n}（支付实扣没落真实库存的「补扣减」形状）触**真实库存**，
     * 属业务规则面（8.51：退款回补库存=业务规则不擅自假设）⇒ 本批 ⛔ 不做、注册表 {@code status_reason}
     * 照实挂「真实库存补扣减未含」。
     *
     * <p>⛔ 证据行 98/102 硬跳（inspect 已把它们标 {@code protectedEvidenceRow=true}，本口对它们零写入，
     * SQL WHERE 里还有第二道 {@code id NOT IN (98,102)}）。
     *
     * @param orderId 请求体 {@code order_id}；{@code null}/&lt;1 ⇒ 409、订单不存在 ⇒ 404（与复算半同形状）
     */
    StockDeltaRepairOutcome repairOrderStockDelta(Long orderId);

    /**
     * 执行一次「收货状态修复」（L2 动作 {@code reconcile_receive_status} 的执行件，
     * MO-A4 · 卡 A-4；2026-10-19 立模板批）。
     *
     * <p>语义 = 注册表 lock_rule 逐字：单行 CAS {@code SET status=3, confirm_status=1,
     * receive_time=NOW() WHERE id=? AND status=2 AND delete_status=0}；0 行 = 并发已抢或状态不符
     * ⇒ 409 {@code CONCURRENT_STATE_CHANGE}。幂等：订单已是「已收货完成态」
     * （status=3 且 confirm_status=1 且 receive_time 非空）⇒ {@code ALREADY_CONSISTENT} 零写入。
     * 非「已发货」且未收货的状态（0/1/4/5…）⇒ 409 {@code ORDER_NOT_RECEIVABLE}（⛔ 不猜状态机）。
     *
     * <p>🔴 目标值不由请求体给（body 只有 {@code order_id}）；受控 = {@code /internal/**} 前缀门 +
     * {@code mall.ops.enabled} 门控。无单商品行依赖 ⇒ 无库存/商品行前置。
     *
     * @param orderId 请求体 {@code order_id}；{@code null}/&lt;1 ⇒ 409、订单不存在 ⇒ 404
     */
    ReceiveStatusOutcome repairReceiveStatus(Long orderId);

    /** 退款结果对账（B-4 / MO-WRAP-W4，方案甲）：以通道查询为权威读数 CAS 回填。 */
    RefundStatusOutcome reconcileRefundStatus(Long applyId);

    /** 退款结果对账结果（形制同 §B2）。 */
    class RefundStatusOutcome {
        /** {@code RECONCILED}（通道答 TRUE，refund_status 0→1）/ {@code REFUND_FAILED_CONFIRMED}（通道答 FALSE，0→2）
         *  / {@code ALREADY_CONSISTENT}（已是 1）/ {@code UNKNOWN}（通道说不清 ⇒ 保持 0，⛔ 不猜）。 */
        public String result;
        public Long applyId;
        /** 修复前的 refund_status（0 未知 / 1 成功 / 2 明确失败）。 */
        public Integer refundStatusBefore;
        public Integer refundStatusAfter;
        /** 通道对这次查询的原始回答：TRUE / FALSE / null（说不清）。 */
        public String channelAnswer;
        /** 受访通道名（{@code local}=本地桩 ⇒ 读数一律标「通道未验」）。 */
        public String channel;
        public int updatedRows;
        public String outcomeCode;
    }

    /** 收货状态修复结果（形制同 §B2）。 */
    class ReceiveStatusOutcome {
        /** {@code RECONCILED}（CAS 真回写）/ {@code ALREADY_CONSISTENT}（已是收货完成态）。 */
        public String result;
        public Long orderId;
        /** 修复前的订单状态（0/1/2/3/…；ALREADY_CONSISTENT 时 = 3）。 */
        public Integer statusBefore;
        /** CAS 写入的 receive_time（ISO 字符串；ALREADY_CONSISTENT = 库里原值）。 */
        public String receiveTime;
        public int updatedRows;
        public String outcomeCode;
    }

    /** 逐单修复的一行结果（一行 = 一个 sku）。 */
    class StockDeltaRepairRow {
        public Long skuId;
        /** 事务内刚读到的 {@code lock_stock} 现值（CAS 的 {@code expectCurrent}）。 */
        public Integer lockStockBefore;
        /** 事务内现算的 Σ在途（CAS 目标值）。 */
        public Integer target;
        /** 本行 CAS 实际改动行数（0 = 该行本已一致，跳过）。 */
        public Integer updatedRows;
        /** 证据行（98/102）：恒 true 且零写入。 */
        public boolean protectedEvidenceRow;
    }

    /** 逐单修复结果（形制同 §B2；{@code outcome_code} 供网关读）。 */
    class StockDeltaRepairOutcome {
        /** {@code RECONCILED}（至少一行真回写）/ {@code ALREADY_CONSISTENT}（全单零偏差）/ {@code NO_STOCK_ROWS}。 */
        public String result;
        public Long orderId;
        public Integer orderStatus;
        public Integer orderDeleteStatus;
        public java.util.List<StockDeltaRepairRow> rows;
        /** 全单 CAS 改动行数合计。 */
        public int updatedRows;
        public String outcomeCode;
    }

    /**
     * 券额度守恒复算结果（L2 动作 {@code reconcile_coupon_quota} 的补发/回收半，MO-D104-3c）。
     *
     * <p>🔴 前后两组的 {@code quotaTotal}（= {@code count + receive_count}）<b>必须逐值相等</b> ——
     * 这一对就是注册表 {@code verifier} 那句「额度守恒」的可读数形态，⛔ 别只用 {@code result} 一个词交账。
     */
    class CouponQuotaOutcome {
        /** {@code RECONCILED}（本次真回写）/ {@code ALREADY_CONSISTENT}（0 行、非异常）。 */
        public String result;
        public Long couponId;
        public Integer countBefore;
        public Integer receiveBefore;
        /** 真源：这张券在 {@code sms_coupon_history} 里实际几条。 */
        public Integer historyRows;
        public Integer countAfter;
        public Integer receiveAfter;
        public Integer quotaTotalBefore;
        public Integer quotaTotalAfter;
        public Integer updatedRows;
        public String outcomeCode;
    }

    /**
     * 执行一次「券额度补发/回收」（L2 动作 {@code reconcile_coupon_quota}，MO-D104-3c）。
     *
     * <p><b>要修的是哪一种账</b>：领取链路是「{@code count-1 / receive_count+1} + 落一条 history」三件事，
     * 而这三件事没有跨语句原子性保证（{@code decreaseCount} 成功、{@code insertHistoryIfQuotaLeft} 被 per_limit
     * 挡下 ⇒ 名额扣了但没领出去）。复算的<b>真源只能是 history 的行数</b>：⛔ 拿账面 {@code receive_count}
     * 去"复算"账面，任何偏差都恒等于 0，那枚口就是假的。
     *
     * <p><b>方向</b>：{@code drift = receive_count - historyRows}。{@code >0} 账面多记了领取 ⇒ 名额被白占 ⇒
     * <b>补发</b>（{@code count+drift}）；{@code <0} 有人绕过守卫领走了 ⇒ <b>回收</b>（{@code count+drift} 自然变小）。
     * 两支合起来是「守恒」：两列同笔写、方向相反 ⇒ 总额不变。
     *
     * <p>🔴 回收不许把剩余名额打成负数（那等于凭空多出一个发券口子）⇒ 服务层预检 + SQL 里 {@code nextCount >= 0}
     * 第二道，与 {@code rollbackCountsOnHistoryDelete} 的 {@code GREATEST} 夹逼同口径。
     *
     * <p>⚪ 与 {@code reconcile_stock_lock_ledger}（D104-1）同形：目标是券模板行不是订单 ⇒ ⛔ 不套订单粒度的
     * {@code ops_lock_execution_auth}；受控 = {@code /internal/**} 前缀门 + {@code mall.ops.enabled} 门控 + SQL 守卫。
     *
     * @param couponId 请求体 {@code coupon_id}；{@code null}/&lt;1 ⇒ 409；模板不存在 ⇒ 404 {@code COUPON_NOT_FOUND}
     */
    CouponQuotaOutcome reconcileCouponQuota(Long couponId);
}
